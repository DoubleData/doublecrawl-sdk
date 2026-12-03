import { describe, expect, it } from 'vitest';
import { readNodesAnswer, NodeSet, CONNECT_TIMEOUT_MS, MAX_NODES, STEADY_REFRESH_MS, URGENT_REFRESH_MS, ABSENCES_BEFORE_DROP } from '../src/nodes.js';
import { QUEUE_MAX, QUEUE_WAIT_MS } from '../src/route.js';
import { BACKOFF_MS, BLACK_HOLE_WINDOW_MS, Selector, type EjectReason } from '../src/select.js';
import { hasContract, readContract } from './support/contract.js';

type Event =
  | { at: number; op: 'eject'; ip: string; reason: EjectReason; returns: boolean }
  | { at: number; op: 'success'; ip: string }
  | { at: number; op: 'timeout' | 'reachable'; ip: string; returns: boolean }
  | { at: number; op: 'prune'; ips: string[] }
  | { at: number; op: 'check'; usable: string[]; nextExpiry: number | null };

interface Contract {
  constants: Record<string, number | number[]>;
  rendezvous: { name: string; sessionId: string; ips: string[]; order: string[] }[];
  answers: {
    name: string;
    status: number;
    headers: [string, string][];
    body: string;
    result: { nodes: string[] } | { notServed: true } | { invalid: true };
  }[];
  merge: { name: string; start: string[]; answers: string[][]; sets: string[][] }[];
  health: { name: string; ips: string[]; events: Event[] }[];
}

const c: Contract = hasContract
  ? readContract('nodes.json')
  : { constants: {}, rendezvous: [], answers: [], merge: [], health: [] };
const named = <T extends { name: string }>(cases: T[]) => cases.map((x) => [x.name, x] as const);
const byIp = (ips: readonly string[]) => [...ips].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));

describe.skipIf(!hasContract)('nodes contract', () => {
  it('constants', () => {
    expect(c.constants).toMatchObject({
      steadyRefreshMs: STEADY_REFRESH_MS,
      urgentRefreshMs: URGENT_REFRESH_MS,
      absencesBeforeDrop: ABSENCES_BEFORE_DROP,
      backoffMs: BACKOFF_MS,
      blackHoleWindowMs: BLACK_HOLE_WINDOW_MS,
      queueWaitMs: QUEUE_WAIT_MS,
      queueMax: QUEUE_MAX,
      connectTimeoutMs: CONNECT_TIMEOUT_MS,
      maxNodes: MAX_NODES,
    });
  });

  it.each(named(c.rendezvous))('rendezvous: %s', (_name, r) => {
    expect(new Selector(() => r.ips).order(r.sessionId)).toEqual(r.order);
  });

  it.each(named(c.answers))('answer: %s', (_name, a) => {
    const got = readNodesAnswer(a.status, a.headers, a.body);
    const want = 'nodes' in a.result ? a.result.nodes : 'notServed' in a.result ? 'not-served' : undefined;
    expect(got).toEqual(want);
  });

  it.each(named(c.merge))('merge: %s', (_name, m) => {
    const set = new NodeSet({ host: 'api.test', fixed: m.start });
    const sets = m.answers.map((answer) => {
      set.merge(answer);
      return byIp(set.current());
    });
    expect(sets).toEqual(m.sets);
  });

  it.each(named(c.health))('health: %s', (_name, h) => {
    let set = h.ips;
    let now = 0;
    const selector = new Selector(() => set, { now: () => now });
    for (const e of h.events) {
      now = e.at;
      const where = `at ${e.at} ${e.op}`;
      switch (e.op) {
        case 'eject':
          expect(selector.eject(e.ip, e.reason), where).toBe(e.returns);
          break;
        case 'success':
          selector.succeeded(e.ip);
          break;
        case 'timeout':
          expect(selector.timedOut(e.ip), where).toBe(e.returns);
          break;
        case 'reachable':
          expect(selector.reachable(e.ip), where).toBe(e.returns);
          break;
        case 'prune':
          set = e.ips;
          selector.prune();
          break;
        case 'check':
          expect(byIp(selector.order(undefined)), where).toEqual(e.usable);
          expect(selector.nextExpiry() ?? null, where).toBe(e.nextExpiry);
          break;
      }
    }
  });
});
