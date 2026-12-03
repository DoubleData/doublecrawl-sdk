import { isIP } from 'node:net';
import { BillingClient, type Billing } from './billing.js';
import { ConfigurationError } from './errors.js';
import { fetchPage, MIN_TIMEOUT_MS, type FetchOptions } from './fetch.js';
import { isHttpUrl, MAX_TIMER_MS, requireKey, send } from './http.js';
import { isIpv4, readNodesAnswer, type NodesAnswer } from './nodes.js';
import type { Page } from './page.js';
import { Route } from './route.js';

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
  /** Timeout of a whole `fetch` call, retries included, in milliseconds: default 95000, at least 90000. */
  timeoutMs?: number | undefined;
  /** Timeout of a whole billing call, retries included, in milliseconds: default 30000. */
  billingTimeoutMs?: number | undefined;
  /** How many times a failed call may be retried, default 1. */
  maxRetries?: number | undefined;
  /**
   * Fixed API server IPv4 addresses that replace discovery, also over `http`; an empty list sends every fetch by
   * the base URL's hostname. Default: the nodes are discovered when the base URL is `https` with a DNS name.
   */
  nodes?: readonly string[] | undefined;
}

/** Limits of a `/nodes` request: a hung node must not stall the refresh every call shares. */
const NODES_TIMEOUT_MS = 5_000;
const NODES_CONNECT_TIMEOUT_MS = 2_000;

/** Client of the DoubleCrawl API. */
export class DoubleCrawl {
  readonly #apiKey: string | undefined;
  readonly #baseUrl: URL;
  readonly #timeoutMs: number;
  readonly #maxRetries: number;
  readonly #route: Route | undefined;
  /** The Billing API, authorised by the billing key. */
  readonly billing: Billing;

  /**
   * Throws `ConfigurationError` when a base URL is not an absolute http(s) URL or has a query, a fragment, a port
   * outside 1 to 65535, whitespace or a control character; when `timeoutMs` is under 90000, `billingTimeoutMs` is
   * not positive, either is past 2147483647 or not finite; or when `maxRetries` is not a whole number of at least 0.
   * Throws it too when a key option is neither a string nor `null`, or when `nodes` is not a list of IPv4
   * addresses. Keys are trimmed, and a blank key counts as missing.
   */
  constructor(options: ClientOptions = {}) {
    this.#apiKey = key('apiKey', options.apiKey, 'DOUBLECRAWL_API_KEY');
    this.#baseUrl = baseUrl('baseUrl', options.baseUrl ?? 'https://api.doublecrawl.com');
    this.#timeoutMs = timeout('timeoutMs', options.timeoutMs ?? 95_000, MIN_TIMEOUT_MS);
    this.#maxRetries = options.maxRetries ?? 1;
    if (!Number.isInteger(this.#maxRetries) || this.#maxRetries < 0) {
      throw new ConfigurationError(`maxRetries must be a whole number of at least 0, got ${this.#maxRetries}`);
    }
    this.#route = route(this.#baseUrl, nodes(options.nodes), this.#apiKey);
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
      'no API key: pass apiKey to new DoubleCrawl() or set DOUBLECRAWL_API_KEY (create one at https://app.doublecrawl.com/keys)',
    );
    return fetchPage(
      {
        apiKey,
        baseUrl: this.#baseUrl,
        timeoutMs: this.#timeoutMs,
        maxRetries: this.#maxRetries,
        userAgent: USER_AGENT,
        route: this.#route,
      },
      url,
      options,
    );
  }
}

/** Checks the `nodes` option: undefined, or a list of IPv4 dotted quads. */
function nodes(value: unknown): readonly string[] | undefined {
  if (value === undefined) return undefined;
  if (!Array.isArray(value) || !value.every(isIpv4)) {
    throw new ConfigurationError('nodes must be a list of IPv4 addresses such as "192.0.2.1"');
  }
  return [...new Set(value)];
}

/**
 * Routing over the API servers for `base`: over the given nodes when there are any; none for an empty list; else discovered
 * when `base` is `https` with a DNS name.
 */
function route(base: URL, fixed: readonly string[] | undefined, apiKey: string | undefined): Route | undefined {
  const host = base.hostname;
  if (fixed?.length === 0) return undefined;
  if (!fixed && (base.protocol !== 'https:' || host === 'localhost' || host.startsWith('[') || isIP(host))) {
    return undefined;
  }
  const fetchNodes = async (ip: string): Promise<NodesAnswer> => {
    if (!apiKey) return undefined;
    const answer = await send(
      {
        url: new URL('nodes', base),
        method: 'GET',
        headers: { Authorization: `Bearer ${apiKey}`, 'User-Agent': USER_AGENT },
      },
      Date.now() + NODES_TIMEOUT_MS,
      undefined,
      { ip, connectTimeoutMs: NODES_CONNECT_TIMEOUT_MS, background: true },
    );
    return readNodesAnswer(answer.status, answer.headers, answer.body.toString('utf8'));
  };
  return new Route({ host, fixed, fetchNodes });
}

/** Checks a timeout option in milliseconds: at least `min` (above 0 when `min` is 0), at most a timer's limit. */
function timeout(name: string, value: number, min: number): number {
  const ok = typeof value === 'number' && value <= MAX_TIMER_MS && (min > 0 ? value >= min : value > 0);
  if (!ok) {
    const low = min > 0 ? `at least ${min}: the service spends up to 85 s per request` : 'above 0';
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
