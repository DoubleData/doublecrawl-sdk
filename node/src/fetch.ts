import { randomBytes } from 'node:crypto';
import { gunzipSync, inflateRawSync, inflateSync } from 'node:zlib';
import {
  APIConnectionError,
  apiError,
  APITimeoutError,
  APIUnavailableError,
  ServerError,
  TargetUnreachedError,
  ValidationError,
} from './errors.js';
import { deadlineIn, isHttpUrl, proxied, send, withRetries, type WireRequest, type WireResponse } from './http.js';
import { CONNECT_TIMEOUT_MS } from './nodes.js';
import { intHeader, Page, retryAfterHeaderMs } from './page.js';
import type { Route } from './route.js';

/**
 * Headers to send to the target: an object (a list value sends the header once per item), or any iterable of
 * name/value pairs, such as an array, a `Headers` or a `Map`. The order they are given in is sent along.
 */
export type TargetHeaders = Record<string, string | readonly string[]> | Iterable<readonly [string, string]>;

/** Options of `DoubleCrawl.fetch`. */
export interface FetchOptions {
  /** HTTP method for the target, default `GET` (also for an empty string); sent upper-cased. */
  method?: string | undefined;
  /** Headers for the target. No `Accept-Encoding` is added unless you set it. */
  headers?: TargetHeaders | undefined;
  /** Body for the target: a string (sent as UTF-8), an `ArrayBuffer` or a view of one, such as a `Uint8Array`. */
  body?: string | ArrayBuffer | ArrayBufferView | undefined;
  /** Two-letter country code the request should leave from; sent, and takes effect when the service honours it. */
  country?: string | undefined;
  /** Session id (`[A-Za-z0-9._-]{1,128}`) to keep identity across calls. */
  sessionId?: string | undefined;
  /** `follow` (default) or `manual` to get redirects back as pages. */
  redirect?: 'follow' | 'manual' | undefined;
  /** `raw` (default) or `markdown` to have an HTML page turned into Markdown. Check `Page.format`: what is not HTML comes back as sent. */
  format?: 'raw' | 'markdown' | undefined;
  /** `full` (default) or `main` to leave out what the page marks up as menu, header, footer and asides; `main` needs `format: 'markdown'`. */
  content?: 'full' | 'main' | undefined;
  /** Request id (`[A-Za-z0-9._-]{1,128}`), default a random 32-hex id. */
  requestId?: string | undefined;
  /** Timeout for the whole call in milliseconds, at least 90000. Defaults to the client's. */
  timeoutMs?: number | undefined;
  /** Aborts the call; it then rejects with the signal's reason. */
  signal?: AbortSignal | undefined;
}

/** What `fetchPage` needs from the client. */
export interface FetchConfig {
  apiKey: string;
  baseUrl: URL;
  timeoutMs: number;
  maxRetries: number;
  userAgent: string;
  /** Routing over the API servers; absent: by hostname. */
  route?: Route | undefined;
}

const TOKEN = /^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/;
const ID = /^[A-Za-z0-9._-]{1,128}$/;
const COUNTRY = /^[A-Za-z]{2}$/;
/** The shortest fetch timeout: the service spends up to 85 s per request. */
export const MIN_TIMEOUT_MS = 90_000;
const RETRY_DELAY_MS = 1000;
/** The service accepts at most 64 names in `headerOrder`. */
const MAX_HEADER_ORDER = 64;

/** Validates the call, sends it with retries and reads the answer; backs `DoubleCrawl.fetch`. */
export async function fetchPage(config: FetchConfig, url: string, options: FetchOptions = {}): Promise<Page> {
  const timeoutMs = options.timeoutMs ?? config.timeoutMs;
  const payload = buildPayload(url, options);
  checkId('sessionId', options.sessionId);
  checkId('requestId', options.requestId);
  if (!(timeoutMs >= MIN_TIMEOUT_MS)) {
    throw new ValidationError(
      `timeoutMs must be at least ${MIN_TIMEOUT_MS}: the service spends up to 85 s per request, got ${timeoutMs}`,
    );
  }
  const deadline = deadlineIn('timeoutMs', timeoutMs);

  const requestId = options.requestId ?? randomBytes(16).toString('hex');
  const body = Buffer.from(JSON.stringify(payload));
  let previous: unknown;
  const attempt = async (n: number) => {
    const attemptId = n === 0 ? requestId : retryId(requestId, n);
    const req: WireRequest = {
      url: new URL('request', config.baseUrl),
      method: 'POST',
      headers: {
        Authorization: `Bearer ${config.apiKey}`,
        'Content-Type': 'application/json',
        'Content-Length': String(body.length),
        'User-Agent': config.userAgent,
        'X-DD-Request-Id': attemptId,
        ...(options.sessionId !== undefined && { 'X-DD-Session-Id': options.sessionId }),
      },
      body,
    };
    const via = (ip?: string) => send(req, deadline, options.signal, { ip, connectTimeoutMs: CONNECT_TIMEOUT_MS });
    const wire =
      config.route && !proxied(config.baseUrl)
        ? await config.route.send(
            { sessionId: options.sessionId, deadline, firstSend: n === 0, signal: options.signal, previous },
            via,
          )
        : await via();
    return readAnswer(wire, attemptId);
  };
  const delayAfter = (err: unknown) => {
    previous = err;
    if (!retryable(err, payload.method)) return null;
    const delay = RETRY_DELAY_MS * (0.8 + Math.random() * 0.4);
    return deadline - Date.now() - delay >= MIN_TIMEOUT_MS ? delay : null;
  };
  return withRetries(config.maxRetries, attempt, delayAfter, options.signal);
}

/** `<id>.r<n>`, cutting `id` so that the whole stays within 128 characters. */
function retryId(id: string, n: number): string {
  const suffix = `.r${n}`;
  return id.slice(0, 128 - suffix.length) + suffix;
}

/** Errors of a `502 target_unreached` whose `X-DD-Retry-After-Ms` is 0: the service says to try again now. */
const retryNow = new WeakSet<Error>();
/** Errors answered under `X-DD-Session-State: rotated`: a new identity, so the call is never sent again unasked. */
const rotated = new WeakSet<Error>();

/** @internal Whether a failed attempt may be sent again. */
export function retryable(err: unknown, method: string): boolean {
  const idempotent = method === 'GET' || method === 'HEAD';
  if (err instanceof APITimeoutError || (err instanceof Error && rotated.has(err))) return false;
  // As its last node's error would be; with no node tried, nothing was reached.
  if (err instanceof APIUnavailableError) return !(err.cause instanceof APIConnectionError) || retryable(err.cause, method);
  if (err instanceof APIConnectionError) {
    if (certificateRejected(err)) return false;
    if ((err.cause as NodeJS.ErrnoException | undefined)?.code === 'ECONNREFUSED') return true;
    return idempotent && (err.status === null || err.status >= 500);
  }
  if (err instanceof TargetUnreachedError) return retryNow.has(err);
  return idempotent && err instanceof ServerError && err.status === 500;
}

/** Codes of a certificate the client rejected: a setup error that a retry cannot mend. */
const CERTIFICATE_ERRORS = new Set([
  'ERR_TLS_CERT_ALTNAME_INVALID',
  'CERT_HAS_EXPIRED',
  'CERT_NOT_YET_VALID',
  'DEPTH_ZERO_SELF_SIGNED_CERT',
  'SELF_SIGNED_CERT_IN_CHAIN',
  'UNABLE_TO_VERIFY_LEAF_SIGNATURE',
  'UNABLE_TO_GET_ISSUER_CERT_LOCALLY',
  'CERT_REVOKED',
  'CERT_UNTRUSTED',
]);

function certificateRejected(err: unknown): boolean {
  for (let e = err; e instanceof Error; e = e.cause) {
    if (CERTIFICATE_ERRORS.has((e as NodeJS.ErrnoException).code ?? '')) return true;
  }
  return false;
}

function buildPayload(url: string, options: FetchOptions): { method: string } & Record<string, unknown> {
  checkUrl(url);
  if (options.country !== undefined && !COUNTRY.test(options.country)) {
    throw new ValidationError(`country must be a two-letter code, got ${JSON.stringify(options.country)}`);
  }
  if (options.redirect !== undefined && options.redirect !== 'follow' && options.redirect !== 'manual') {
    throw new ValidationError(`redirect must be "follow" or "manual", got ${JSON.stringify(options.redirect)}`);
  }
  if (options.format !== undefined && options.format !== 'raw' && options.format !== 'markdown') {
    throw new ValidationError(`format must be "raw" or "markdown", got ${JSON.stringify(options.format)}`);
  }
  if (options.content !== undefined && options.content !== 'full' && options.content !== 'main') {
    throw new ValidationError(`content must be "full" or "main", got ${JSON.stringify(options.content)}`);
  }
  if (options.content === 'main' && options.format !== 'markdown') {
    throw new ValidationError('content "main" needs format "markdown"');
  }
  const headers = targetHeaders(options.headers);
  return {
    url,
    method: (options.method || 'GET').toUpperCase(),
    headers: Object.fromEntries(headers),
    // The order the caller gave its headers in, kept by the service for application headers. The service
    // accepts at most 64 names in headerOrder; it places unlisted headers after the listed ones.
    ...(headers.size > 0 && { headerOrder: [...headers.keys()].slice(0, MAX_HEADER_ORDER) }),
    ...(options.body !== undefined && { body: bodyBytes(options.body).toString('base64') }),
    ...(options.country !== undefined && { country: options.country.toLowerCase() }),
    ...(options.redirect === 'manual' && { redirect: 'manual' }),
    ...(options.format !== undefined && { format: options.format }),
    ...(options.content !== undefined && { content: options.content }),
  };
}

function checkUrl(url: string): void {
  if (!isHttpUrl(url)) {
    throw new ValidationError(
      `url must be http or https with a host, a port of 1 to 65535 if any, and no whitespace or control characters, got ${JSON.stringify(url)}`,
    );
  }
}

function checkId(name: string, value: string | undefined): void {
  if (value !== undefined && !ID.test(value)) {
    throw new ValidationError(`${name} must be 1-128 characters of [A-Za-z0-9._-], got ${JSON.stringify(value)}`);
  }
}

function targetHeaders(headers: TargetHeaders = {}): Map<string, string[]> {
  if (typeof headers !== 'object' || headers === null) {
    throw new ValidationError('headers must be an object or an iterable of [name, value] pairs');
  }
  const entries: Iterable<unknown> = Symbol.iterator in headers ? headers : Object.entries(headers);
  const grouped = new Map<string, string[]>();
  for (const entry of entries) {
    const [name, value] = Array.isArray(entry) ? (entry as unknown[]) : [];
    if (typeof name !== 'string' || !TOKEN.test(name)) {
      throw new ValidationError(`invalid header name ${JSON.stringify(name)}`);
    }
    const values: unknown = typeof value === 'string' ? [value] : value;
    if (!Array.isArray(values) || !values.every((v) => typeof v === 'string')) {
      throw new ValidationError(`header ${name} must be a string or an array of strings`);
    }
    grouped.set(name, [...(grouped.get(name) ?? []), ...(values as string[])]);
  }
  return grouped;
}

function bodyBytes(body: unknown): Buffer {
  if (typeof body === 'string') return Buffer.from(body);
  if (body instanceof ArrayBuffer) return Buffer.from(body);
  if (ArrayBuffer.isView(body)) return Buffer.from(body.buffer, body.byteOffset, body.byteLength);
  throw new ValidationError('body must be a string, an ArrayBuffer or an ArrayBufferView');
}

/** @internal The page of a target's answer; throws the error of any other. */
export function readAnswer(wire: WireResponse, requestId: string): Page {
  const headers = new Headers();
  for (const [name, value] of wire.headers) headers.append(name, value);
  const answeredBy = headers.get('x-dd-answered-by');
  if (answeredBy === 'target') {
    const body = decode(headers.get('content-encoding'), wire.body);
    if (body !== wire.body) {
      headers.delete('content-encoding');
      headers.delete('content-length');
    }
    return new Page(wire.status, headers, new Uint8Array(body), requestId);
  }
  if (answeredBy === 'double-router') throw serviceError(wire.status, headers, wire.body);
  throw new APIConnectionError(`an answer with status ${wire.status} did not come from the service`, {
    status: wire.status,
  });
}

/** Decoded bodies larger than this are kept as sent, so a small hostile body cannot exhaust memory. */
const MAX_DECODED_BYTES = 16 << 20;

/**
 * Decodes a gzip or deflate (zlib or raw) body; returns `body` itself when it is not one, fails to decode or
 * would decode to more than 16 MiB.
 */
function decode(encoding: string | null, body: Buffer): Buffer {
  const name = encoding?.trim().toLowerCase();
  const decoders = name === 'gzip' ? [gunzipSync] : name === 'deflate' ? [inflateSync, inflateRawSync] : [];
  for (const decoder of decoders) {
    try {
      return decoder(body, { maxOutputLength: MAX_DECODED_BYTES });
    } catch {
      // try the next decoder, else keep the body as sent
    }
  }
  return body;
}

function serviceError(status: number, headers: Headers, body: Buffer) {
  let parsed: { code?: unknown; error?: unknown; requestId?: unknown } = {};
  try {
    parsed = (JSON.parse(body.toString('utf8')) as typeof parsed | null) ?? {};
  } catch {
    // not the service's JSON: the code stays "unknown"
  }
  const code = typeof parsed.code === 'string' && parsed.code !== '' ? parsed.code : 'unknown';
  const message = typeof parsed.error === 'string' && parsed.error !== '' ? parsed.error : code;
  const serviceRetryAfterMs = intHeader(headers, 'x-dd-retry-after-ms');
  const err = apiError(message, {
    status,
    code,
    requestId: headers.get('x-dd-request-id') ?? (typeof parsed.requestId === 'string' ? parsed.requestId : null),
    retryAfterMs: serviceRetryAfterMs ?? retryAfterHeaderMs(headers),
  });
  if (err instanceof TargetUnreachedError && serviceRetryAfterMs === 0) retryNow.add(err);
  if (headers.get('x-dd-session-state') === 'rotated') rotated.add(err);
  return err;
}
