import { BillingClient, type Billing } from './billing.js';
import { ConfigurationError } from './errors.js';
import { fetchPage, MIN_TIMEOUT_MS, type FetchOptions } from './fetch.js';
import { isHttpUrl, MAX_TIMER_MS, requireKey } from './http.js';
import type { Page } from './page.js';

declare const __VERSION__: string;

const USER_AGENT = `doublecrawl-sdk-node/${__VERSION__}`;

/** Options of `new DoubleCrawl()`. */
export interface ClientOptions {
  /** Fetch API key; when absent, `null` or blank, the `DOUBLECRAWL_API_KEY` environment variable. */
  apiKey?: string | null | undefined;
  /** Billing API key; when absent, `null` or blank, the `DOUBLECRAWL_BILLING_KEY` environment variable. */
  billingKey?: string | null | undefined;
  /** Fetch API base URL, default `https://api.doublecrawl.com`. */
  baseUrl?: string | undefined;
  /** Billing API base URL, default `https://app.doublecrawl.com/api/v1`. */
  billingBaseUrl?: string | undefined;
  /** Timeout of a whole `fetch` call, retries included, in milliseconds: default 165000, at least 155000. */
  timeoutMs?: number | undefined;
  /** Timeout of a whole billing call, retries included, in milliseconds: default 30000. */
  billingTimeoutMs?: number | undefined;
  /** How many times a failed call may be retried, default 1. */
  maxRetries?: number | undefined;
}

/** Client of the DoubleCrawl API. */
export class DoubleCrawl {
  readonly #apiKey: string | undefined;
  readonly #baseUrl: URL;
  readonly #timeoutMs: number;
  readonly #maxRetries: number;
  /** The Billing API, authorised by the billing key. */
  readonly billing: Billing;

  /**
   * Throws `ConfigurationError` when a base URL is not an absolute http(s) URL or has a query, a fragment, a port
   * outside 1 to 65535, whitespace or a control character; when `timeoutMs` is under 155000, `billingTimeoutMs` is
   * not positive, either is past 2147483647 or not finite; or when `maxRetries` is not a whole number of at least 0.
   * Throws it too when a key option is neither a string nor `null`. Keys are trimmed, and a blank key counts as
   * missing.
   */
  constructor(options: ClientOptions = {}) {
    this.#apiKey = key('apiKey', options.apiKey, 'DOUBLECRAWL_API_KEY');
    this.#baseUrl = baseUrl('baseUrl', options.baseUrl ?? 'https://api.doublecrawl.com');
    this.#timeoutMs = timeout('timeoutMs', options.timeoutMs ?? 165_000, MIN_TIMEOUT_MS);
    this.#maxRetries = options.maxRetries ?? 1;
    if (!Number.isInteger(this.#maxRetries) || this.#maxRetries < 0) {
      throw new ConfigurationError(`maxRetries must be a whole number of at least 0, got ${this.#maxRetries}`);
    }
    this.billing = new BillingClient({
      billingKey: key('billingKey', options.billingKey, 'DOUBLECRAWL_BILLING_KEY'),
      baseUrl: baseUrl('billingBaseUrl', options.billingBaseUrl ?? 'https://app.doublecrawl.com/api/v1'),
      timeoutMs: timeout('billingTimeoutMs', options.billingTimeoutMs ?? 30_000, 0),
      maxRetries: this.#maxRetries,
      userAgent: USER_AGENT,
    });
  }

  /**
   * Fetches `url` through the service.
   *
   * Resolves with the target's answer as a `Page` whatever its status; rejects with an `APIError`
   * subclass when the service itself answers with an error.
   */
  async fetch(url: string, options?: FetchOptions): Promise<Page> {
    const apiKey = requireKey(
      this.#apiKey,
      'API key',
      'no API key: pass apiKey to new DoubleCrawl() or set DOUBLECRAWL_API_KEY',
    );
    return fetchPage(
      {
        apiKey,
        baseUrl: this.#baseUrl,
        timeoutMs: this.#timeoutMs,
        maxRetries: this.#maxRetries,
        userAgent: USER_AGENT,
      },
      url,
      options,
    );
  }
}

/** Checks a timeout option in milliseconds: at least `min` (above 0 when `min` is 0), at most a timer's limit. */
function timeout(name: string, value: number, min: number): number {
  const ok = typeof value === 'number' && value <= MAX_TIMER_MS && (min > 0 ? value >= min : value > 0);
  if (!ok) {
    const low = min > 0 ? `at least ${min}: the service spends up to 150 s per request` : 'above 0';
    throw new ConfigurationError(`${name} must be ${low}, and at most ${MAX_TIMER_MS}; got ${String(value)}`);
  }
  return value;
}

/** A key without surrounding whitespace, from the option `name` or else the environment variable `env`. */
function key(name: string, option: string | null | undefined, env: string): string | undefined {
  if (option != null && typeof option !== 'string') throw new ConfigurationError(`${name} must be a string`);
  return option?.trim() || process.env[env]?.trim() || undefined;
}

/** Parses a base URL, with a trailing slash so that relative paths resolve under it. */
function baseUrl(name: string, value: string): URL {
  if (isHttpUrl(value) && !/[?#]/.test(value)) {
    try {
      return new URL(value.endsWith('/') ? value : `${value}/`);
    } catch {
      // a host the WHATWG parser refuses, such as one with a percent sign: reported below
    }
  }
  throw new ConfigurationError(
    `${name} must be an absolute http(s) URL with a host, a port of 1 to 65535 if any, no query or fragment, and no whitespace or control characters, got ${JSON.stringify(value)}`,
  );
}
