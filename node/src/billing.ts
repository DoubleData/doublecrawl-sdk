import { APIConnectionError, APIError, apiError, DoubleCrawlError, ValidationError } from './errors.js';
import { deadlineIn, requireKey, send, withRetries, type WireResponse } from './http.js';
import { retryAfterHeaderMs } from './page.js';

/** A lot of credits: what was granted or bought, and what is left of it. */
export interface Lot {
  /** Id of the lot. */
  id: string;
  /** Where the credits came from, such as `signup` or a top-up. */
  source: string;
  /** Credits the lot started with. */
  amount: number;
  /** Credits still left in the lot. */
  remaining: number;
  /** When the lot expires; `null` when it never does. */
  expiresAt: Date | null;
  /** When the lot was granted or bought. */
  createdAt: Date;
}

/** Credits left, in total and per lot. */
export interface Balance {
  /** Credits left across all lots. */
  total: number;
  /** The lots the credits come from. */
  lots: Lot[];
}

/** Requests and credits of one key or agent, per day when asked `byDay`. */
export interface UsageItem {
  /** The API key, when the requests came from one. */
  keyId: string | null;
  /** The agent, when the requests came from one. */
  agentId: string | null;
  /** Name of the key or agent. */
  name: string;
  /**
   * The UTC day (`YYYY-MM-DD`) of a `byDay` report, else `null`. A string on purpose: JavaScript has no
   * date-only type, and a `Date` would add a time and a time zone the service does not mean.
   */
  day: string | null;
  /** Requests made. */
  requests: number;
  /** Credits spent. */
  credits: number;
}

/** Your own requests and the credits they spent over a period. */
export interface Usage {
  /** First UTC day of the period (`YYYY-MM-DD`), inclusive. A string on purpose, like `UsageItem.day`. */
  from: string;
  /** Day after the period (`YYYY-MM-DD`): exclusive. */
  to: string;
  /** How the items are grouped: `key` (per key or agent) or `day` (per key or agent and day). */
  by: 'key' | 'day' | (string & {});
  /** One item per key or agent, or per key or agent and day. */
  items: UsageItem[];
  /** Requests and credits over the whole period. */
  totals: { requests: number; credits: number };
}

/** An invoice for a purchase of credits. */
export interface Invoice {
  /** Id of the invoice. */
  id: string;
  /** When the invoice was issued. */
  date: Date;
  /** Invoice number, once one is assigned. */
  number: string | null;
  /** What the invoice is for. */
  description: string | null;
  /** Amount in minor units (cents) of the invoice currency. */
  amountCents: number;
  /** Payment status of the invoice. */
  status: 'paid' | 'partially_refunded' | 'refunded' | 'open' | 'void' | 'uncollectible' | (string & {});
  /** Link to the invoice PDF, when there is one. */
  pdfUrl: string | null;
  /** Link to the invoice page, when there is one. */
  hostedUrl: string | null;
}

/** One page of invoices, newest first. */
export interface InvoicePage {
  /** The invoices on this page. */
  items: Invoice[];
  /** Pass to `invoices({ cursor })` for the next page; `null` on the last one. */
  nextCursor: string | null;
}

/** A DoubleCrawl API key (the key itself is never returned). */
export interface Key {
  /** Id of the key. */
  id: string;
  /** Name given to the key. */
  name: string;
  /** Who created the key. */
  owner: string;
  /** Whether the key can be used. */
  status: 'active' | 'expired' | 'revoked' | (string & {});
  /** When the key was created. */
  createdAt: Date;
  /** When the key was last used; `null` when never. */
  lastUsedAt: Date | null;
}

/** An agent connected to the account. */
export interface Agent {
  /** Id of the agent. */
  id: string;
  /** Name of the agent. */
  name: string;
  /** The agent software, such as `claude-code`. */
  client: string;
  /** Who connected the agent, when known. */
  owner: string | null;
  /** Whether the agent can be used. */
  status: 'active' | 'revoked' | (string & {});
  /** When the agent was connected. */
  createdAt: Date;
  /** When the agent was last used; `null` when never. */
  lastUsedAt: Date | null;
}

/** A UTC day: a `Date` (its UTC day is used) or a `YYYY-MM-DD` string. */
export type Day = Date | string;

/** Options of `billing.usage()`. Without `from` and `to` the service reports the last 30 days, today included. */
export interface UsageOptions {
  /** First day, inclusive. */
  from?: Day | undefined;
  /** Day after the last one: exclusive. */
  to?: Day | undefined;
  /** One item per key or agent and day instead of per key or agent. */
  byDay?: boolean | undefined;
}

/** Options of `billing.invoices()`. */
export interface InvoicesOptions {
  /** The previous page's `nextCursor`; omit for the first page. */
  cursor?: string | null | undefined;
}

/** The Billing API: credits, usage, invoices, keys and agents of the account the billing key belongs to. */
export interface Billing {
  /** Credits left, with the lots they come from. */
  balance(): Promise<Balance>;
  /** Requests and credits per key or agent, or per key or agent and day with `byDay`. `to` is exclusive. */
  usage(options?: UsageOptions): Promise<Usage>;
  /** One page of invoices, newest first; pass the previous page's `nextCursor` as `cursor` for the next. */
  invoices(options?: InvoicesOptions): Promise<InvoicePage>;
  /** The account's DoubleCrawl API keys. */
  keys(): Promise<Key[]>;
  /** The agents connected to the account. */
  agents(): Promise<Agent[]>;
}

/** What `BillingClient` needs from the client. */
export interface BillingConfig {
  billingKey: string | undefined;
  baseUrl: URL;
  timeoutMs: number;
  maxRetries: number;
  userAgent: string;
}

const CREDITS = new Set(['total', 'amount', 'remaining', 'credits']);
const TIMESTAMPS = new Set(['date', 'createdAt', 'expiresAt', 'lastUsedAt']);
const DAY = /^\d{4}-\d{2}-\d{2}$/;
const ISO_TIMESTAMP = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/;
const MAX_WAIT_MS = 30_000;

/** The `Billing` implementation behind `DoubleCrawl.billing`. */
export class BillingClient implements Billing {
  readonly #config: BillingConfig;

  constructor(config: BillingConfig) {
    this.#config = config;
  }

  balance(): Promise<Balance> {
    return this.#get('balance', 'lots');
  }

  async usage(options: UsageOptions = {}): Promise<Usage> {
    const query = new URLSearchParams();
    if (options.from !== undefined) query.set('from', day('from', options.from));
    if (options.to !== undefined) query.set('to', day('to', options.to));
    if (options.byDay) query.set('by', 'day');
    const usage = await this.#get<Usage>('usage', 'items', query);
    for (const item of usage.items) item.day ??= null;
    return usage;
  }

  invoices(options: InvoicesOptions = {}): Promise<InvoicePage> {
    return this.#get('invoices', 'items', new URLSearchParams(options.cursor ? { cursor: options.cursor } : {}));
  }

  async keys(): Promise<Key[]> {
    return (await this.#get<{ items: Key[] }>('keys', 'items')).items;
  }

  async agents(): Promise<Agent[]> {
    return (await this.#get<{ items: Agent[] }>('agents', 'items')).items;
  }

  /** GETs `path`; the answer must be an object whose `list` field is an array of objects. */
  async #get<T>(path: string, list: 'items' | 'lots', query?: URLSearchParams): Promise<T> {
    const { billingKey, baseUrl, timeoutMs, maxRetries, userAgent } = this.#config;
    const key = requireKey(
      billingKey,
      'billing key',
      'no billing key: pass billingKey to new DoubleCrawl() or set DOUBLECRAWL_BILLING_KEY (create one at https://app.doublecrawl.com/keys)',
    );
    const deadline = deadlineIn('billingTimeoutMs', timeoutMs);
    const url = new URL(path, baseUrl);
    url.search = query?.toString() ?? '';
    const attempt = async () => {
      const wire = await send(
        {
          url,
          method: 'GET',
          headers: { Authorization: `Bearer ${key}`, Accept: 'application/json', 'User-Agent': userAgent },
        },
        deadline,
      );
      return read<T>(wire, list);
    };
    const delayAfter = (err: unknown, n: number) => {
      if (!(err instanceof APIError && (err.status === 429 || err.status === 503))) return null;
      const delay = Math.min(err.retryAfterMs ?? (n === 0 ? 1000 : 2000), MAX_WAIT_MS);
      // Leave a second for the next attempt; otherwise the caller gets this error rather than a timeout.
      return Date.now() + delay + 1000 <= deadline ? delay : null;
    };
    return withRetries(maxRetries, attempt, delayAfter);
  }
}

function day(name: string, value: Day): string {
  const text = value instanceof Date && !Number.isNaN(value.getTime()) ? value.toISOString().slice(0, 10) : value;
  if (typeof text !== 'string' || !DAY.test(text)) {
    throw new ValidationError(`${name} must be a valid Date or a YYYY-MM-DD string, got ${String(value)}`);
  }
  return text;
}

function read<T>(wire: WireResponse, list: string): T {
  if (wire.status >= 200 && wire.status < 300) {
    let value: unknown;
    try {
      value = JSON.parse(wire.body.toString('utf8'), revive);
    } catch (err) {
      if (!(err instanceof SyntaxError)) throw err;
      throw new APIConnectionError(`the billing answer with status ${wire.status} is not JSON`, {
        status: wire.status,
        cause: err,
      });
    }
    const items = isObject(value) ? value[list] : undefined;
    if (!Array.isArray(items) || !items.every(isObject)) {
      throw new APIConnectionError(`the billing answer with status ${wire.status} has no ${list} list`, {
        status: wire.status,
      });
    }
    return value as T;
  }
  let problem: { code?: unknown; title?: unknown; detail?: unknown } = {};
  try {
    problem = (JSON.parse(wire.body.toString('utf8')) as typeof problem | null) ?? {};
  } catch {
    // not a problem document: the code stays "unknown"
  }
  const code = typeof problem.code === 'string' && problem.code !== '' ? problem.code : 'unknown';
  const title = typeof problem.title === 'string' && problem.title !== '' ? problem.title : code;
  const detail = typeof problem.detail === 'string' && problem.detail !== '' ? `: ${problem.detail}` : '';
  throw apiError(title + detail, {
    status: wire.status,
    code,
    requestId: null,
    retryAfterMs: retryAfterHeaderMs(new Headers(wire.headers)),
  });
}

function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/**
 * Turns credits into safe integers and ISO 8601 timestamps into `Date`s while parsing. Credits arrive as
 * strings; a number has already lost precision when it is not a safe integer, so it is rejected the same way.
 * Keyed on field names at any depth: fine while no answer reuses these names for something else.
 */
function revive(key: string, value: unknown): unknown {
  if (CREDITS.has(key) && (typeof value === 'string' || typeof value === 'number')) {
    const text = String(value);
    const credits = Number(value);
    if (!/^-?\d+$/.test(text) || !Number.isSafeInteger(credits)) {
      throw new DoubleCrawlError(`${key} ${text} cannot be represented exactly as a number`);
    }
    return credits;
  }
  if (TIMESTAMPS.has(key) && value !== null) {
    const date = typeof value === 'string' && ISO_TIMESTAMP.test(value) ? new Date(value) : null;
    if (!date || Number.isNaN(date.getTime())) {
      throw new DoubleCrawlError(`${key} ${JSON.stringify(value)} is not an ISO 8601 timestamp`);
    }
    return date;
  }
  return value;
}
