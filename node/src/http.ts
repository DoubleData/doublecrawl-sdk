import { request as httpRequest, type IncomingMessage } from 'node:http';
import { request as httpsRequest } from 'node:https';
import { setTimeout as sleep } from 'node:timers/promises';
import { APIConnectionError, APITimeoutError, ConfigurationError, ValidationError } from './errors.js';

export interface WireRequest {
  url: URL;
  method: string;
  headers: Record<string, string>;
  body?: Uint8Array;
}

export interface WireResponse {
  status: number;
  /** Raw header pairs in arrival order, duplicates kept. */
  headers: [string, string][];
  body: Buffer;
}

/**
 * Whether `url` is http(s) with a non-empty host and, when present, a port of 1 to 65535, judged by string rules
 * on the scheme and authority only. ASCII whitespace and control characters are refused anywhere; otherwise the
 * path, query and fragment are never judged, so invalid percent-escapes and non-ASCII text pass unchanged.
 */
export function isHttpUrl(url: unknown): url is string {
  if (typeof url !== 'string' || NOT_VISIBLE.test(url)) return false;
  const authority = /^https?:\/\/([^/?#]*)/i.exec(url)?.[1];
  if (authority === undefined) return false;
  const hostAndPort = authority.slice(authority.lastIndexOf('@') + 1);
  const [, host, port] = /^(\[[^\]]+\]|[^[:]*)(?::(\d{0,5}))?$/.exec(hostAndPort) ?? [];
  return !!host && (!port || (Number(port) >= 1 && Number(port) <= 65535));
}

/** Matches an ASCII space or control character (U+0000 to U+0020, U+007F). */
const NOT_VISIBLE = /[^\x21-\x7e\x80-\uffff]/;
/** Matches an ASCII control character (U+0000 to U+001F, U+007F). */
const CONTROL = /[^\x20-\x7e\x80-\uffff]/;

/**
 * Returns `key`; throws `ConfigurationError` when it is missing, with `missing` as the message, or when it holds a
 * control character, naming it `label` and never showing the key.
 */
export function requireKey(key: string | undefined, label: string, missing: string): string {
  if (!key) throw new ConfigurationError(missing);
  if (CONTROL.test(key)) throw new ConfigurationError(`the ${label} contains a control character`);
  return key;
}

/** The longest a Node.js timer can wait, in milliseconds. */
export const MAX_TIMER_MS = 2_147_483_647;

/**
 * The epoch-ms deadline `timeoutMs` from now; throws `ValidationError`, naming the option `name`, for a timeout a
 * timer cannot hold.
 */
export function deadlineIn(name: string, timeoutMs: number): number {
  if (!(timeoutMs > 0 && timeoutMs <= MAX_TIMER_MS)) {
    throw new ValidationError(`${name} must be a positive number of at most ${MAX_TIMER_MS}, got ${timeoutMs}`);
  }
  return Date.now() + timeoutMs;
}

/**
 * Sends one request and reads the whole answer. Throws `APITimeoutError` when `deadline` (epoch ms)
 * passes, `APIConnectionError` when the connection fails, and the reason of `signal` when it aborts.
 */
export async function send(req: WireRequest, deadline: number, signal?: AbortSignal): Promise<WireResponse> {
  signal?.throwIfAborted();
  const controller = new AbortController();
  const abort = () => controller.abort();
  const timer = setTimeout(abort, Math.max(0, deadline - Date.now()));
  signal?.addEventListener('abort', abort, { once: true });
  try {
    const res = await new Promise<IncomingMessage>((resolve, reject) => {
      const request = req.url.protocol === 'https:' ? httpsRequest : httpRequest;
      const outgoing = request(req.url, { method: req.method, headers: req.headers, signal: controller.signal }, resolve);
      outgoing.on('error', reject);
      outgoing.end(req.body);
    });
    const chunks: Buffer[] = [];
    for await (const chunk of res) chunks.push(chunk as Buffer);
    return { status: res.statusCode ?? 0, headers: pairs(res.rawHeaders), body: Buffer.concat(chunks) };
  } catch (err) {
    signal?.throwIfAborted();
    if (controller.signal.aborted) throw new APITimeoutError('the request timed out', { cause: err });
    throw new APIConnectionError(`could not reach ${req.url.host}: ${(err as Error).message}`, { cause: err });
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', abort);
  }
}

function pairs(raw: string[]): [string, string][] {
  const out: [string, string][] = [];
  for (let i = 0; i < raw.length; i += 2) out.push(raw.slice(i, i + 2) as [string, string]);
  return out;
}

/**
 * Runs `attempt(0)`, then `attempt(1)`… while it throws, at most `maxRetries` more times. After a failure
 * `delayAfter` gives the wait before the next attempt, or `null` to give up and throw the failure.
 */
export async function withRetries<T>(
  maxRetries: number,
  attempt: (n: number) => Promise<T>,
  delayAfter: (err: unknown, n: number) => number | null,
  signal?: AbortSignal,
): Promise<T> {
  for (let n = 0; ; n++) {
    try {
      return await attempt(n);
    } catch (err) {
      const delay = n < maxRetries ? delayAfter(err, n) : null;
      if (delay === null) throw err;
      await sleep(delay, undefined, signal && { signal }).catch((sleepErr: unknown) => {
        signal?.throwIfAborted();
        throw sleepErr;
      });
    }
  }
}
