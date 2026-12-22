import type { Page } from './page.js';

/** Base class of every error this SDK throws. */
export class DoubleCrawlError extends Error {
  override name = 'DoubleCrawlError';
}

/** An argument was rejected locally; nothing was sent. */
export class ValidationError extends DoubleCrawlError {
  override name = 'ValidationError';
}

/** The client is missing configuration it needs, such as an API key. */
export class ConfigurationError extends DoubleCrawlError {
  override name = 'ConfigurationError';
}

/** The service could not be reached, or something other than the service answered. */
export class APIConnectionError extends DoubleCrawlError {
  override name = 'APIConnectionError';
  /** HTTP status of an answer that did not come from the service, else `null`. */
  readonly status: number | null;

  constructor(message: string, options: { status?: number; cause?: unknown } = {}) {
    super(message, options);
    this.status = options.status ?? null;
  }
}

/** No API server was usable; `cause` is the last node's error, if any. Retried as a refused connection. */
export class APIUnavailableError extends APIConnectionError {
  override name = 'APIUnavailableError';
}

/** The call's timeout passed before an answer arrived. */
export class APITimeoutError extends APIConnectionError {
  override name = 'APITimeoutError';
}

/** Details the service sends with an error answer. */
export interface APIErrorFields {
  /** HTTP status of the answer. */
  status: number;
  /** Machine-readable error code, `"unknown"` when the answer carried none. */
  code: string;
  /** Request id the service reported, if any. */
  requestId: string | null;
  /** How long the service asks to wait before trying again, in milliseconds. */
  retryAfterMs: number | null;
}

/** The service answered with an error. */
export class APIError extends DoubleCrawlError {
  override name = 'APIError';
  /** HTTP status of the answer. */
  readonly status: number;
  /** Machine-readable error code, `"unknown"` when the answer carried none. */
  readonly code: string;
  /** Request id the service reported, if any. */
  readonly requestId: string | null;
  /** How long the service asks to wait before trying again, in milliseconds. */
  readonly retryAfterMs: number | null;

  /** @internal Made by the SDK from the service's answer. The message ends with the status, code and request id. */
  constructor(message: string, fields: APIErrorFields) {
    const details = [`status ${fields.status}`, `code ${fields.code}`];
    if (fields.requestId) details.push(`request id ${fields.requestId}`);
    super(`${message} (${details.join(', ')})`);
    this.status = fields.status;
    this.code = fields.code;
    this.requestId = fields.requestId;
    this.retryAfterMs = fields.retryAfterMs;
  }
}

/** 400, 404, 405, 408, 413 or 422: the request was malformed or cannot be carried. */
export class BadRequestError extends APIError {
  override name = 'BadRequestError';
}

/** 401: the key is missing or unknown. */
export class AuthenticationError extends APIError {
  override name = 'AuthenticationError';
}

/** 402 `credits_exhausted`: no credits left. */
export class InsufficientCreditsError extends APIError {
  override name = 'InsufficientCreditsError';
}

/** 402 other than `credits_exhausted`: a cost or key limit is reached. */
export class LimitReachedError extends APIError {
  override name = 'LimitReachedError';
}

/** 403: the key may not do this. */
export class PermissionDeniedError extends APIError {
  override name = 'PermissionDeniedError';
}

/** 403 `target_blocked`, from routers before ADR 0076: the domain is on DoubleCrawl's restricted list. Never retried; not billed unless the URL redirected to a restricted domain (then the fetch is billed, content withheld). */
export class TargetBlockedError extends PermissionDeniedError {
  override name = 'TargetBlockedError';
}

/** 429: too many requests (`concurrency_limit_reached`), or the target's domain is paced (`target_rate_limited`, not billed). */
export class RateLimitError extends APIError {
  override name = 'RateLimitError';
}

/** 502 `target_unreached`: no route reached the target. */
export class TargetUnreachedError extends APIError {
  override name = 'TargetUnreachedError';
}

/** Any other 5xx. */
export class ServerError extends APIError {
  override name = 'ServerError';
}

/** Thrown by `Page.raiseForOutcome()` when the target said the page is absent. */
export class AbsentError extends DoubleCrawlError {
  override name = 'AbsentError';

  /** @internal Thrown by `Page.raiseForOutcome()`. */
  constructor(
    message: string,
    /** The page the target answered with. */
    readonly page: Page,
  ) {
    super(message);
  }
}

/** Thrown by `Page.raiseForOutcome()` when the target refused or did not deliver. */
export class RefusedError extends DoubleCrawlError {
  override name = 'RefusedError';

  /** @internal Thrown by `Page.raiseForOutcome()`. */
  constructor(
    message: string,
    /** The page the target answered with. */
    readonly page: Page,
  ) {
    super(message);
  }
}

const BAD_REQUEST = new Set([400, 404, 405, 408, 413, 422]);

/** Picks the error class for an error answer from its status and code. */
export function apiError(message: string, fields: APIErrorFields): APIError {
  const { status, code } = fields;
  if (BAD_REQUEST.has(status)) return new BadRequestError(message, fields);
  if (status === 401) return new AuthenticationError(message, fields);
  if (status === 402) {
    return code === 'credits_exhausted'
      ? new InsufficientCreditsError(message, fields)
      : new LimitReachedError(message, fields);
  }
  if (status === 403) {
    return code === 'target_blocked'
      ? new TargetBlockedError(message, fields)
      : new PermissionDeniedError(message, fields);
  }
  if (status === 429) return new RateLimitError(message, fields);
  if (status === 502 && code === 'target_unreached') return new TargetUnreachedError(message, fields);
  if (status >= 500) return new ServerError(message, fields);
  return new APIError(message, fields);
}
