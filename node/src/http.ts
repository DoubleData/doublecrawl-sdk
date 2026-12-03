import { Agent as HttpAgent, globalAgent as httpGlobalAgent, request as httpRequest, type IncomingMessage } from 'node:http';
import { Agent as HttpsAgent, globalAgent as httpsGlobalAgent, request as httpsRequest } from 'node:https';
import { isIP } from 'node:net';
import { checkServerIdentity, type PeerCertificate } from 'node:tls';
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

/** How a send to a router node failed: never connected, dropped after connecting, or out of time. */
export type FailureKind = 'connect' | 'reset' | 'timeout';

const kinds = new WeakMap<object, FailureKind>();

/** The kind `send` gave the error, if any. */
export function failureKind(err: unknown): FailureKind | undefined {
  return typeof err === 'object' && err !== null ? kinds.get(err) : undefined;
}

/** Gives `err` a failure kind; returns it. */
export function withKind<E extends Error>(err: E, kind: FailureKind): E {
  kinds.set(err, kind);
  return err;
}

/** How `send` connects. */
export interface SendOptions {
  /** Connect to this IP; SNI, certificate check and `Host` stay the URL's host. */
  ip?: string | undefined;
  /** Agent for `ip`; default one kept per scheme, base host and IP. */
  agent?: HttpAgent | undefined;
  /** From when the request has a new socket until it is connected (TLS included); running out is `connect`. */
  connectTimeoutMs?: number | undefined;
  /** Keeps no process alive: for a refresh no caller waits on. */
  background?: boolean | undefined;
}

/**
 * One pool per base host and node, so a connection to one node is never used for a send meant for another node,
 * nor for another base host. Grows by every base host and IP ever routed to (64 per /nodes answer at most).
 */
const nodeAgents = new Map<string, HttpAgent>();

function nodeAgent(url: URL, ip: string): HttpAgent {
  const { protocol } = url;
  const key = `${protocol}//${url.host}|${ip}`;
  let agent = nodeAgents.get(key);
  if (!agent) {
    // Idle sockets close before the router's own keep-alive timeout would.
    const o = { keepAlive: true, timeout: 4_000 };
    agent = protocol === 'https:' ? new HttpsAgent(o) : new HttpAgent(o);
    nodeAgents.set(key, agent);
  }
  return agent;
}

/**
 * TLS options that check the certificate against the base host while connecting to a node's IP: SNI for a name;
 * for an IP literal no SNI (TLS forbids it) and a check against that IP, not the node's.
 */
function tlsHost(hostname: string) {
  const bare = hostname.replace(/^\[|\]$/g, '');
  return isIP(bare)
    ? { checkServerIdentity: (_host: string, cert: PeerCertificate) => checkServerIdentity(bare, cert) }
    : { servername: hostname };
}

/**
 * Whether a request to `url` would go through a proxy or an agent other than Node's own: Node's environment proxy
 * (`NODE_USE_ENV_PROXY`, `--use-env-proxy`) on the global agent, or a global agent replaced by another class.
 */
export function proxied(url: URL): boolean {
  const https = url.protocol === 'https:';
  const agent = https ? httpsGlobalAgent : httpGlobalAgent;
  if (agent.constructor !== (https ? HttpsAgent : HttpAgent)) return true;
  // NO_PROXY is not read: a host it excludes also goes by hostname, which is always safe.
  const env = (agent as { options?: { proxyEnv?: Record<string, string | undefined> | null } }).options?.proxyEnv;
  return !!(env && (https ? env.https_proxy || env.HTTPS_PROXY : env.http_proxy || env.HTTP_PROXY));
}

/**
 * Sends one request and reads the whole answer. Throws `APITimeoutError` when `deadline` (epoch ms)
 * passes, `APIConnectionError` when the connection fails, and the reason of `signal` when it aborts. Errors
 * other than the abort carry a `failureKind`.
 */
export async function send(
  req: WireRequest,
  deadline: number,
  signal?: AbortSignal,
  opts: SendOptions = {},
): Promise<WireResponse> {
  signal?.throwIfAborted();
  const controller = new AbortController();
  const abort = () => controller.abort();
  const timer = setTimeout(abort, Math.max(0, deadline - Date.now()));
  let connectTimer: ReturnType<typeof setTimeout> | undefined;
  let connected = false;
  if (opts.background) timer.unref();
  signal?.addEventListener('abort', abort, { once: true });
  try {
    const res = await new Promise<IncomingMessage>((resolve, reject) => {
      const tls = req.url.protocol === 'https:';
      const { ip, connectTimeoutMs } = opts;
      const outgoing = (tls ? httpsRequest : httpRequest)(
        req.url,
        {
          method: req.method,
          headers: ip === undefined ? req.headers : { Host: req.url.host, ...req.headers },
          signal: controller.signal,
          ...(ip !== undefined && {
            host: ip,
            hostname: ip,
            agent: opts.agent ?? nodeAgent(req.url, ip),
            ...(tls && tlsHost(req.url.hostname)),
          }),
        },
        resolve,
      );
      outgoing.on('socket', (socket) => {
        if (opts.background) socket.unref();
        if (outgoing.reusedSocket) {
          connected = true;
          return;
        }
        if (connectTimeoutMs !== undefined) {
          connectTimer = setTimeout(
            () => outgoing.destroy(new Error(`not connected within ${connectTimeoutMs} ms`)),
            connectTimeoutMs,
          );
          if (opts.background) connectTimer.unref();
        }
        socket.once(tls ? 'secureConnect' : 'connect', () => {
          connected = true;
          clearTimeout(connectTimer);
        });
      });
      outgoing.on('error', reject);
      outgoing.end(req.body);
    });
    const chunks: Buffer[] = [];
    for await (const chunk of res) chunks.push(chunk as Buffer);
    return { status: res.statusCode ?? 0, headers: pairs(res.rawHeaders), body: Buffer.concat(chunks) };
  } catch (err) {
    signal?.throwIfAborted();
    if (controller.signal.aborted) throw withKind(new APITimeoutError('the request timed out', { cause: err }), 'timeout');
    const message = `could not reach ${req.url.host}${opts.ip === undefined ? '' : ` at ${opts.ip}`}: ${(err as Error).message}`;
    throw withKind(new APIConnectionError(message, { cause: err }), connected ? 'reset' : 'connect');
  } finally {
    clearTimeout(timer);
    clearTimeout(connectTimer);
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
