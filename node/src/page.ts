import { AbsentError, RefusedError } from './errors.js';

/** What the target said about the request, from `X-DD-Target-Outcome`. */
export type TargetOutcome = 'delivered' | 'absent' | 'refused' | 'unreached' | 'request_error';

/** Whether a session was started, continued or replaced by the service. */
export type SessionState = 'new' | 'continued' | 'rotated';

/** The target's answer, relayed by the service. */
export class Page {
  /** HTTP status the target answered with. */
  readonly status: number;
  /** The target's headers; gzip/deflate bodies arrive decoded, without `Content-Encoding` and `Content-Length`. */
  readonly headers: Headers;
  /** The body as received, decoded from gzip/deflate when the target sent it so. */
  readonly body: Uint8Array;
  /** The target's outcome: `delivered`, `absent`, `refused`, `unreached` or `request_error`. */
  readonly outcome: TargetOutcome | (string & {});
  /** Request id of the call. */
  readonly requestId: string;
  /** URL the page was finally fetched from after redirects, when the service reports it. */
  readonly finalUrl: string | null;
  /** How many redirects were followed, when the service reports it. */
  readonly redirects: number | null;
  /** Session id the service used, when the call had one. */
  readonly sessionId: string | null;
  /** Whether the session was new, continued or rotated. */
  readonly sessionState: SessionState | (string & {}) | null;
  /** `markdown` when the body was turned into Markdown, `raw` when it is as the target sent it; `null` unless `format: 'markdown'` was asked for. */
  readonly format: 'markdown' | 'raw' | (string & {}) | null;
  /** Why the body stayed `raw` (`not_html`, `status`, `empty`, `too_large`, ...), else `null`. */
  readonly formatReason: string | null;
  /** How long the service advises waiting before asking again, in milliseconds. The target's own `Retry-After` is not read. */
  readonly retryAfterMs: number | null;

  /** @internal Pages are made by `DoubleCrawl.fetch`. */
  constructor(status: number, headers: Headers, body: Uint8Array, requestId: string) {
    this.status = status;
    this.headers = headers;
    this.body = body;
    this.outcome = headers.get('x-dd-target-outcome') ?? '';
    this.requestId = headers.get('x-dd-request-id') ?? requestId;
    this.finalUrl = headers.get('x-dd-final-url');
    this.redirects = intHeader(headers, 'x-dd-redirects');
    this.sessionId = headers.get('x-dd-session-id');
    this.sessionState = headers.get('x-dd-session-state');
    this.format = headers.get('x-dd-format');
    this.formatReason = headers.get('x-dd-format-reason');
    this.retryAfterMs = intHeader(headers, 'x-dd-retry-after-ms');
  }

  /** The body as UTF-8 text; invalid bytes become U+FFFD. */
  text(): string {
    return new TextDecoder().decode(this.body);
  }

  /** The body parsed as JSON. `T` is not checked against the data; throws `SyntaxError` when the body is not JSON. */
  json<T = unknown>(): T {
    return JSON.parse(this.text()) as T;
  }

  /**
   * Returns this page when it was delivered; throws `AbsentError` or `RefusedError` otherwise. The name is shared
   * with the DoubleCrawl SDKs in other languages.
   */
  raiseForOutcome(): this {
    if (this.outcome === 'delivered') return this;
    const message = `target answered ${this.status} (${this.outcome || 'no outcome'})`;
    throw this.outcome === 'absent' ? new AbsentError(message, this) : new RefusedError(message, this);
  }
}

/** A header holding a non-negative safe integer in plain digits, else `null`. */
export function intHeader(headers: Headers, name: string): number | null {
  const value = headers.get(name)?.trim();
  return value !== undefined && /^\d+$/.test(value) ? safe(Number(value)) : null;
}

/** The `Retry-After` header as milliseconds, else `null`. */
export function retryAfterHeaderMs(headers: Headers): number | null {
  const seconds = intHeader(headers, 'retry-after');
  return seconds === null ? null : safe(seconds * 1000);
}

function safe(value: number): number | null {
  return Number.isSafeInteger(value) ? value : null;
}
