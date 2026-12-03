/** Why a node was taken out of use: never reached, dropped after the request was written, or silent. */
export type EjectReason = 'connect' | 'reset' | 'black-hole';

/** Backoff of an ejection by consecutive-ejection streak; the last one repeats. */
export const BACKOFF_MS: readonly number[] = [5_000, 10_000, 20_000, 60_000];
/** A timeout on a node that succeeded this recently is not a black hole. */
export const BLACK_HOLE_WINDOW_MS = 10_000;

interface Health {
  streak: number;
  until: number;
  reason?: EjectReason | undefined;
  lastSuccess?: number | undefined;
}

const encoder = new TextEncoder();

/** FNV-1a 64-bit over the UTF-8 bytes of `text`. */
function fnv1a64(text: string): bigint {
  let h = 0xcbf29ce484222325n;
  for (const b of encoder.encode(text)) h = ((h ^ BigInt(b)) * 0x100000001b3n) & 0xffffffffffffffffn;
  return h;
}

/** Orders router nodes for a call (rendezvous hashing per session, else random) and tracks their health. */
export class Selector {
  readonly #health = new Map<string, Health>();
  readonly #current: () => readonly string[];
  readonly #now: () => number;
  readonly #random: () => number;

  constructor(current: () => readonly string[], opts: { now?: (() => number) | undefined; random?: (() => number) | undefined } = {}) {
    this.#current = current;
    this.#now = opts.now ?? Date.now;
    this.#random = opts.random ?? Math.random;
  }

  /** The usable nodes, in the order a call tries them. */
  order(sessionId: string | undefined): string[] {
    return this.#sorted(
      this.#current().filter((ip) => this.#usable(ip)),
      sessionId,
    );
  }

  /** Every node, ejected ones too. */
  all(sessionId: string | undefined): string[] {
    return this.#sorted(this.#current(), sessionId);
  }

  /** Usable nodes and those ejected only for never being reached: none of them can have acted on a call. */
  probeable(sessionId: string | undefined): string[] {
    return this.#sorted(
      this.#current().filter((ip) => this.#usable(ip) || this.#health.get(ip)?.reason === 'connect'),
      sessionId,
    );
  }

  /** Starts a backoff; returns false, changing nothing, inside one already running. */
  eject(ip: string, reason: EjectReason): boolean {
    const now = this.#now();
    const h = this.#health.get(ip);
    if (h && h.until > now) return false;
    const streak = (h?.streak ?? 0) + 1;
    const backoff = BACKOFF_MS[Math.min(streak, BACKOFF_MS.length) - 1] as number;
    this.#health.set(ip, { ...h, streak, until: now + backoff, reason });
    return true;
  }

  /** Ends any backoff and resets the streak, also inside a running backoff. */
  succeeded(ip: string): void {
    this.#health.set(ip, { streak: 0, until: 0, lastSuccess: this.#now() });
  }

  /**
   * The node answered `/nodes`: ends a `connect` ejection and resets its streak; other ejections stand. Not a
   * success for `timedOut`. Returns true when it ended a running backoff.
   */
  reachable(ip: string): boolean {
    const h = this.#health.get(ip);
    if (h?.reason !== 'connect') return false;
    this.#health.set(ip, { ...h, streak: 0, until: 0, reason: undefined });
    return h.until > this.#now();
  }

  /** A call to the node timed out: ejects it as a black hole unless it succeeded in the last 10 s. */
  timedOut(ip: string): boolean {
    const last = this.#health.get(ip)?.lastSuccess;
    if (last !== undefined && this.#now() - last <= BLACK_HOLE_WINDOW_MS) return false;
    return this.eject(ip, 'black-hole');
  }

  /** Epoch ms when the earliest running backoff ends, or undefined when none runs. */
  nextExpiry(): number | undefined {
    const now = this.#now();
    let min: number | undefined;
    for (const ip of this.#current()) {
      const until = this.#health.get(ip)?.until ?? 0;
      if (until > now && (min === undefined || until < min)) min = until;
    }
    return min;
  }

  /** Drops the state of nodes no longer in the set. */
  prune(): void {
    const live = new Set(this.#current());
    for (const ip of this.#health.keys()) if (!live.has(ip)) this.#health.delete(ip);
  }

  #usable(ip: string): boolean {
    return (this.#health.get(ip)?.until ?? 0) <= this.#now();
  }

  #sorted(ips: readonly string[], sessionId: string | undefined): string[] {
    if (sessionId === undefined) {
      const out = [...ips];
      for (let i = out.length - 1; i > 0; i--) {
        const j = Math.floor(this.#random() * (i + 1));
        [out[i], out[j]] = [out[j] as string, out[i] as string];
      }
      return out;
    }
    return ips
      .map((ip) => ({ ip, w: fnv1a64(`${sessionId}\u0000${ip}`) }))
      .sort((a, b) => (a.w === b.w ? (a.ip < b.ip ? -1 : a.ip > b.ip ? 1 : 0) : a.w > b.w ? -1 : 1))
      .map((x) => x.ip);
  }
}
