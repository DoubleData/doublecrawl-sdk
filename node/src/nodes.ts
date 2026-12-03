import { promises as dns } from 'node:dns';

export const STEADY_REFRESH_MS = 30_000;
export const URGENT_REFRESH_MS = 5_000;
export const ABSENCES_BEFORE_DROP = 3;
/** Most entries of a `/nodes` answer that are kept. */
export const MAX_NODES = 64;
/** Bounds every connect, and the DNS lookup of the API servers. */
export const CONNECT_TIMEOUT_MS = 5_000;

const IPV4 = /^(25[0-5]|2[0-4]\d|1\d\d|[1-9]\d|\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]\d|\d)){3}$/;

/** Whether `value` is an IPv4 address in dotted-quad form, without leading zeros or whitespace. */
export const isIpv4 = (value: unknown): value is string => typeof value === 'string' && IPV4.test(value);

/** What a `/nodes` answer says: a list of nodes, that `/nodes` is not served, or nothing usable (`undefined`). */
export type NodesAnswer = string[] | 'not-served' | undefined;

/**
 * Reads a `/nodes` answer, untrusted input: `{"nodes":[{"ip":"…"}, …]}` with IPv4 entries only, duplicates folded,
 * at most 64; the service's own `404` is `not-served`; anything else `undefined`.
 */
export function readNodesAnswer(status: number, headers: readonly [string, string][], body: string): NodesAnswer {
  const answeredBy = headers.find(([name]) => name.toLowerCase() === 'x-dd-answered-by')?.[1];
  if (status === 404 && answeredBy === 'double-router') return 'not-served';
  if (status !== 200) return undefined;
  let parsed: unknown;
  try {
    parsed = JSON.parse(body);
  } catch {
    return undefined;
  }
  const list = isObject(parsed) ? parsed.nodes : undefined;
  if (!Array.isArray(list)) return undefined;
  const ips = new Set<string>();
  for (const entry of list) {
    const ip = isObject(entry) ? entry.ip : undefined;
    if (isIpv4(ip)) ips.add(ip);
  }
  return [...ips].slice(0, MAX_NODES);
}

function isObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

export interface NodeSetOptions {
  /** The base URL's host, resolved for its A records. */
  host: string;
  /** A fixed set (the `nodes` option): no discovery. */
  fixed?: readonly string[] | undefined;
  /** Default: A records through `dns.promises.resolve4`, bounded by the connect timeout. */
  lookup?: ((host: string) => Promise<string[]>) | undefined;
  /** Asks one node for `/nodes`; a throw, `undefined` or an empty list means ask the next. */
  fetchNodes?: ((ip: string) => Promise<NodesAnswer>) | undefined;
  now?: (() => number) | undefined;
  /** The set changed. */
  onChange?: (() => void) | undefined;
  /** A node answered `/nodes` (a list or not served). */
  onReached?: ((ip: string) => void) | undefined;
  /** The order nodes are asked for `/nodes` in. */
  askOrder?: ((ips: readonly string[]) => readonly string[]) | undefined;
}

/** The API servers behind the base host: DNS until a node answers `/nodes`, then `/nodes`. Refreshed by calls. */
export class NodeSet {
  #nodes: readonly string[];
  readonly #absences = new Map<string, number>();
  readonly #opts: NodeSetOptions;
  readonly #now: () => number;
  #lastRefresh: number | undefined;
  #notServed = false;
  #inflight: Promise<void> | undefined;

  constructor(opts: NodeSetOptions) {
    this.#opts = opts;
    this.#now = opts.now ?? Date.now;
    this.#nodes = [...(opts.fixed ?? [])];
  }

  current(): readonly string[] {
    return this.#nodes;
  }

  /** Whether a refresh has completed. */
  get refreshed(): boolean {
    return this.#lastRefresh !== undefined;
  }

  /**
   * Refreshes when due: every 30 s, every 5 s when `urgent` (unless `/nodes` is not served) or while the set is
   * empty. At most one runs at a time; never rejects.
   */
  refresh(urgent: boolean): Promise<void> {
    if (this.#opts.fixed) return Promise.resolve();
    if (this.#inflight) return this.#inflight;
    if (!this.#due(urgent)) return Promise.resolve();
    this.#inflight = this.#run()
      .catch(() => {})
      .finally(() => {
        this.#inflight = undefined;
      });
    return this.#inflight;
  }

  /**
   * Merges a non-empty answer: new IPs join at once, a known IP leaves after 3 consecutive answers without it. An
   * empty answer changes nothing. Returns whether the set changed.
   */
  merge(answer: readonly string[]): boolean {
    if (answer.length === 0) return false;
    const next = [...new Set(answer)];
    for (const ip of next) this.#absences.delete(ip);
    for (const ip of this.#nodes) {
      if (next.includes(ip)) continue;
      const missed = (this.#absences.get(ip) ?? 0) + 1;
      if (missed >= ABSENCES_BEFORE_DROP) this.#absences.delete(ip);
      else {
        this.#absences.set(ip, missed);
        next.push(ip);
      }
    }
    const changed = next.length !== this.#nodes.length || next.some((ip) => !this.#nodes.includes(ip));
    this.#nodes = next;
    return changed;
  }

  #due(urgent: boolean): boolean {
    if (this.#lastRefresh === undefined) return true;
    // A service without /nodes gains nothing from being asked faster.
    const fast = (urgent && !this.#notServed) || this.#nodes.length === 0;
    return this.#now() - this.#lastRefresh >= (fast ? URGENT_REFRESH_MS : STEADY_REFRESH_MS);
  }

  async #run(): Promise<void> {
    try {
      if (this.#nodes.length > 0) {
        const answer = await this.#ask();
        if (answer === 'not-served') this.#notServed = true;
        else if (answer) {
          this.#notServed = false;
          this.#apply(answer);
          return;
        }
      }
      this.#apply(await this.#lookup());
    } finally {
      this.#lastRefresh = this.#now();
    }
  }

  /** Asks the nodes in turn until one answers a non-empty list or not served. */
  async #ask(): Promise<string[] | 'not-served' | undefined> {
    const { fetchNodes, askOrder } = this.#opts;
    if (!fetchNodes) return undefined;
    for (const ip of askOrder ? askOrder(this.#nodes) : this.#nodes) {
      try {
        const answer = await fetchNodes(ip);
        if (answer === undefined) continue;
        this.#opts.onReached?.(ip);
        if (answer === 'not-served' || answer.length > 0) return answer;
      } catch {
        // ask the next node
      }
    }
    return undefined;
  }

  async #lookup(): Promise<string[]> {
    try {
      return await (this.#opts.lookup ?? resolve4)(this.#opts.host);
    } catch {
      return [];
    }
  }

  #apply(answer: readonly string[]): void {
    if (this.merge(answer)) this.#opts.onChange?.();
  }
}

/** The host's A records, within the connect timeout. */
async function resolve4(host: string): Promise<string[]> {
  const resolver = new dns.Resolver();
  const timer = setTimeout(() => resolver.cancel(), CONNECT_TIMEOUT_MS);
  timer.unref();
  try {
    return await resolver.resolve4(host);
  } finally {
    clearTimeout(timer);
  }
}
