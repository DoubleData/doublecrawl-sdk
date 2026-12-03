import { APIUnavailableError } from './errors.js';
import { MIN_TIMEOUT_MS } from './fetch.js';
import { failureKind } from './http.js';
import { NodeSet, type NodeSetOptions } from './nodes.js';
import { Selector } from './select.js';

/** The longest a call waits in the queue for a usable node. */
export const QUEUE_WAIT_MS = 10_000;
/** Most calls of one client waiting in the queue; past it a call fails at once. */
export const QUEUE_MAX = 1_000;
/** Keeps what follows a wait clear of the attempt floor by more than timer jitter. */
const FLOOR_MARGIN_MS = 50;

export type RouteOptions = Pick<NodeSetOptions, 'host' | 'fixed' | 'lookup' | 'fetchNodes'> & {
  random?: (() => number) | undefined;
};

export interface RouteCall {
  sessionId?: string | undefined;
  /** Epoch ms; the whole call ends by then. */
  deadline: number;
  /** The call's first send is exempt from the attempt floor. */
  firstSend: boolean;
  signal?: AbortSignal | undefined;
  /** The error the retry policy re-sends after: the cause of an `unavailable` before any node was tried. */
  previous?: unknown;
}

/** One send to a node, or by hostname when `ip` is undefined. Errors carry a `failureKind`. */
export type Attempt<T> = (ip: string | undefined) => Promise<T>;

const BELOW_FLOOR = `less than ${MIN_TIMEOUT_MS} ms of the call's timeout left`;

/** Picks a node per send, fails over when a node was never reached, and queues calls while none is usable. */
export class Route {
  readonly #nodes: NodeSet;
  readonly #selector: Selector;
  readonly #waiters = new Set<() => void>();
  #waiting = 0;
  #releaseTimer: ReturnType<typeof setTimeout> | undefined;
  #releaseAt = Infinity;
  readonly #host: string;

  constructor(opts: RouteOptions) {
    this.#host = opts.host;
    this.#nodes = new NodeSet({
      ...opts,
      onChange: () => {
        this.#selector.prune();
        this.#releaseAll();
      },
      // A node that answers /nodes is reachable: its `connect` ejection ends, and queued calls may go.
      onReached: (ip) => {
        if (this.#selector.reachable(ip)) this.#releaseAll();
      },
      askOrder: (ips) => {
        const usable = new Set(this.#selector.order(undefined));
        return [...ips.filter((ip) => usable.has(ip)), ...ips.filter((ip) => !usable.has(ip))];
      },
    });
    this.#selector = new Selector(() => this.#nodes.current(), { random: opts.random });
  }

  #unavailable(why: string, cause: unknown): APIUnavailableError {
    return new APIUnavailableError(`could not connect to ${this.#host}: ${why}; retry later`, { cause });
  }

  /** Sends through the nodes in order; by hostname while the set is empty. */
  async send<T>(call: RouteCall, attempt: Attempt<T>): Promise<T> {
    // Only the first calls wait, for the first lookup, which is bounded by the connect timeout.
    if (!this.#nodes.refreshed && this.#nodes.current().length === 0) await abortable(this.#nodes.refresh(false), call.signal);
    this.#refresh();
    // Discovery never fails a call: with no node known, by hostname.
    if (this.#nodes.current().length === 0) return attempt(undefined);
    let exempt = call.firstSend;
    let last = call.previous;
    let order = this.#selector.order(call.sessionId);
    for (;;) {
      for (const ip of order) {
        if (!exempt && call.deadline - Date.now() < MIN_TIMEOUT_MS) throw this.#unavailable(BELOW_FLOOR, last);
        exempt = false;
        try {
          const out = await attempt(ip);
          this.#selector.succeeded(ip);
          return out;
        } catch (err) {
          const kind = failureKind(err);
          if (kind !== 'connect') {
            if (kind === 'reset') this.#eject(ip, 'reset');
            else if (kind === 'timeout' && this.#selector.timedOut(ip)) this.#refresh();
            throw err;
          }
          // Never reached: the next node gets the same request, nothing of it was seen.
          this.#eject(ip, 'connect');
          last = err;
        }
      }
      // A send after a wait is never the call's first: the floor applies.
      exempt = false;
      order = await this.#wait(call, last);
    }
  }

  /**
   * Waits for a backoff to end, the set to change or a node to answer `/nodes`, then returns every node. A wait
   * that runs out with the floor left returns the nodes that never acted on a call; otherwise `unavailable`.
   */
  async #wait(call: RouteCall, last: unknown): Promise<string[]> {
    const now = Date.now();
    const until = Math.min(now + QUEUE_WAIT_MS, call.deadline - MIN_TIMEOUT_MS - FLOOR_MARGIN_MS);
    if (until <= now) throw this.#unavailable(BELOW_FLOOR, last);
    if (this.#waiting >= QUEUE_MAX) throw this.#unavailable(`${QUEUE_MAX} calls already wait for one`, last);
    this.#waiting++;
    let release: (() => void) | undefined;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let onAbort: (() => void) | undefined;
    try {
      const released = await new Promise<boolean>((resolve, reject) => {
        release = () => resolve(true);
        this.#waiters.add(release);
        timer = setTimeout(() => resolve(false), until - now);
        onAbort = () => reject(call.signal?.reason);
        call.signal?.addEventListener('abort', onAbort, { once: true });
        if (call.signal?.aborted) onAbort();
        this.#armRelease();
        this.#refresh();
      });
      if (released) return this.#selector.all(call.sessionId);
      if (call.deadline - Date.now() >= MIN_TIMEOUT_MS) {
        const probe = this.#selector.probeable(call.sessionId);
        if (probe.length > 0) return probe;
      }
      throw this.#unavailable('none came back while the call waited', last);
    } finally {
      this.#waiting--;
      if (release) this.#waiters.delete(release);
      clearTimeout(timer);
      if (onAbort) call.signal?.removeEventListener('abort', onAbort);
    }
  }

  /** One timer, for the earliest backoff end. */
  #armRelease(): void {
    const at = this.#selector.nextExpiry();
    if (at === undefined || at >= this.#releaseAt) return;
    clearTimeout(this.#releaseTimer);
    this.#releaseAt = at;
    this.#releaseTimer = setTimeout(
      () => {
        this.#releaseTimer = undefined;
        this.#releaseAt = Infinity;
        this.#refresh();
        // Early by a millisecond, or every node failed again meanwhile: wait for the next backoff end.
        if (this.#selector.order(undefined).length > 0) this.#releaseAll();
        else this.#armRelease();
      },
      Math.max(0, at - Date.now()),
    );
    // The waiters keep their own timers; this one alone must not keep a process alive.
    this.#releaseTimer.unref();
  }

  #releaseAll(): void {
    clearTimeout(this.#releaseTimer);
    this.#releaseTimer = undefined;
    this.#releaseAt = Infinity;
    const waiters = [...this.#waiters];
    this.#waiters.clear();
    for (const release of waiters) release();
  }

  #eject(ip: string, reason: 'connect' | 'reset'): void {
    if (this.#selector.eject(ip, reason)) this.#refresh();
  }

  /** Never awaited by a call: discovery's latency and failures stay off it. */
  #refresh(): void {
    void this.#nodes.refresh(this.#selector.nextExpiry() !== undefined || this.#waiting > 0);
  }
}

/** `promise`, or the abort reason of `signal` as soon as it aborts. */
async function abortable<T>(promise: Promise<T>, signal: AbortSignal | undefined): Promise<T> {
  if (!signal) return promise;
  signal.throwIfAborted();
  let onAbort: (() => void) | undefined;
  try {
    return await Promise.race([
      promise,
      new Promise<never>((_, reject) => {
        onAbort = () => reject(signal.reason);
        signal.addEventListener('abort', onAbort, { once: true });
      }),
    ]);
  } finally {
    if (onAbort) signal.removeEventListener('abort', onAbort);
  }
}
