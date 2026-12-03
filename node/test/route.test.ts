import { createServer as createHttpServer, globalAgent as httpGlobalAgent } from 'node:http';
import { Agent as HttpsAgent, createServer as createTlsServer } from 'node:https';
import type { AddressInfo } from 'node:net';
import type { TLSSocket } from 'node:tls';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { APIConnectionError, APITimeoutError, APIUnavailableError, ConfigurationError, DoubleCrawl } from '../src/index.js';
import { fetchPage } from '../src/fetch.js';
import { failureKind, proxied, send, withKind, withRetries, type FailureKind } from '../src/http.js';
import type { NodesAnswer } from '../src/nodes.js';
import { QUEUE_MAX, Route, type RouteCall, type RouteOptions } from '../src/route.js';
import { Selector } from '../src/select.js';
import { startFakeServer, targetReply, type FakeServer } from './support/fake-server.js';
import { cert, certIp1, certIp2, key, keyIp1, keyIp2 } from './support/tls.js';

const [A, B, C] = ['10.0.0.1', '10.0.0.2', '10.0.0.3'] as [string, string, string];
const T0 = 1_000_000;

const fail = (kind: FailureKind) =>
  withKind(kind === 'timeout' ? new APITimeoutError(kind) : new APIConnectionError(kind), kind);

/** A fake attempt: `plan(ip, n)` returns a failure kind to throw, or nothing to answer `{ ip }`. */
function fakeAttempt(plan: (ip: string | undefined, n: number) => FailureKind | undefined = () => undefined) {
  const tried: (string | undefined)[] = [];
  const attempt = async (ip: string | undefined) => {
    tried.push(ip);
    const kind = plan(ip, tried.length - 1);
    if (kind) throw fail(kind);
    return { ip };
  };
  return { tried, attempt };
}

const newRoute = (o: Partial<RouteOptions> = {}) => new Route({ host: 'api.test', fixed: [A, B, C], ...o });
const callFor = (o: Partial<RouteCall> = {}): RouteCall => ({ deadline: Date.now() + 95_000, firstSend: true, ...o });
/** Settles `p` into a value or the error, so a pending rejection is never unhandled. */
const settle = <T>(p: Promise<T>) => p.then((v) => v, (e: unknown) => e);
const first = (sessionId: string, ips = [A, B, C]) => new Selector(() => ips).order(sessionId);

describe('route', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
    vi.setSystemTime(T0);
  });
  afterEach(() => vi.useRealTimers());

  it('S1 a session pins a node', async () => {
    const route = newRoute();
    const { tried, attempt } = fakeAttempt();
    for (let i = 0; i < 5; i++) await route.send(callFor({ sessionId: 'abc' }), attempt);
    expect(tried).toEqual(Array(5).fill(first('abc')[0]));
  });

  it.each(['S2 refused connect', 'S3 connect timeout', 'S4 TLS handshake failure'])(
    '%s fails over and ejects the node',
    async () => {
      const route = newRoute();
      const order = first('abc');
      const { tried, attempt } = fakeAttempt((ip) => (ip === order[0] ? 'connect' : undefined));
      expect(await route.send(callFor({ sessionId: 'abc' }), attempt)).toEqual({ ip: order[1] });
      await route.send(callFor({ sessionId: 'abc' }), attempt);
      expect(tried).toEqual([order[0], order[1], order[1]]);
    },
  );

  it('S5 a reset is ejected and goes to the caller, not failed over', async () => {
    const route = newRoute();
    const order = first('abc');
    const { tried, attempt } = fakeAttempt((_ip, n) => (n === 0 ? 'reset' : undefined));
    const err = await settle(route.send(callFor({ sessionId: 'abc' }), attempt));
    expect(failureKind(err)).toBe('reset');
    expect(tried).toEqual([order[0]]);
    await route.send(callFor({ sessionId: 'abc' }), attempt);
    expect(tried[1]).toBe(order[1]);
  });

  it('S6 a timeout ejects a node without a success in the last 10 s only', async () => {
    const route = newRoute({ fixed: [A, B] });
    const sessions = ['1', '2', '3', '4', '5', '6'];
    const onA = sessions.find((s) => first(s, [A, B])[0] === A) as string;
    const onB = sessions.find((s) => first(s, [A, B])[0] === B) as string;
    const { tried, attempt } = fakeAttempt((_ip, n) => (n === 1 || n === 3 ? 'timeout' : undefined));
    const call = (sessionId: string) => settle(route.send(callFor({ sessionId }), attempt));
    await call(onB);
    expect(await call(onA)).toBeInstanceOf(APITimeoutError);
    await call(onA); // A is a black hole: to B
    vi.advanceTimersByTime(9_000);
    expect(await call(onB)).toBeInstanceOf(APITimeoutError); // B succeeded 9 s before
    await call(onB);
    expect(tried).toEqual([B, A, B, B, B]);
  });

  it('S7 any HTTP answer is a success for health', async () => {
    const route = newRoute({ fixed: [A, B] });
    const answers: Record<string, number> = { [A]: 200, [B]: 502 };
    const attempt = async (ip: string | undefined) => ({ status: answers[ip as string] as number });
    const onA = ['1', '2', '3', '4', '5', '6'].find((s) => first(s, [A, B])[0] === A) as string;
    const onB = ['1', '2', '3', '4', '5', '6'].find((s) => first(s, [A, B])[0] === B) as string;
    expect((await route.send(callFor({ sessionId: onA }), attempt)).status).toBe(200);
    expect((await route.send(callFor({ sessionId: onB }), attempt)).status).toBe(502);
    // Succeeded nodes: a timeout within 10 s ejects neither.
    vi.advanceTimersByTime(5_000);
    const timeout = () => Promise.reject(fail('timeout'));
    await settle(route.send(callFor({ sessionId: onA }), timeout));
    await settle(route.send(callFor({ sessionId: onB }), timeout));
    expect((await route.send(callFor({ sessionId: onA }), attempt)).status).toBe(200);
    expect((await route.send(callFor({ sessionId: onB }), attempt)).status).toBe(502);
  });

  it('S8 all nodes refused: the call waits until the first backoff ends', async () => {
    const route = newRoute({ fixed: [A, B] });
    const { tried, attempt } = fakeAttempt(() => (Date.now() < T0 + 5_000 ? 'connect' : undefined));
    // The default 95 s timeout leaves under 5 s for the queue: a longer one.
    const out = settle(route.send(callFor({ deadline: T0 + 200_000 }), attempt));
    await vi.advanceTimersByTimeAsync(4_999);
    expect(tried).toHaveLength(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(await out).toHaveProperty('ip');
    expect(tried).toHaveLength(3);
  });

  it('S9 a full queue fails the next call at once', async () => {
    const route = newRoute({ fixed: [A] });
    let refuse = true;
    const { attempt } = fakeAttempt(() => (refuse ? 'connect' : undefined));
    const waiting = Array.from({ length: QUEUE_MAX }, () => settle(route.send(callFor(), attempt)));
    await vi.advanceTimersByTimeAsync(0);
    const err = await settle(route.send(callFor(), attempt));
    expect(err).toBeInstanceOf(APIUnavailableError);
    expect((err as Error).message).toBe('could not connect to api.test: 1000 calls already wait for one; retry later');
    expect(err).toBeInstanceOf(APIConnectionError);
    refuse = false;
    await vi.advanceTimersByTimeAsync(5_000);
    for (const w of await Promise.all(waiting)) expect(w).toHaveProperty('ip');
  });

  it('S10 a wait that runs out tries the connect-ejected nodes once more', async () => {
    const route = newRoute({ fixed: [A, B] });
    const { tried, attempt } = fakeAttempt((_ip, n) => (n < 6 ? 'connect' : undefined));
    const out = settle(route.send(callFor({ deadline: T0 + 200_000 }), attempt));
    await vi.advanceTimersByTimeAsync(5_000); // backoff 5 s ends; both fail again: 10 s
    await vi.advanceTimersByTimeAsync(10_000); // both fail again: 20 s, longer than the wait
    expect(tried).toHaveLength(6);
    await vi.advanceTimersByTimeAsync(9_999);
    expect(tried).toHaveLength(6);
    await vi.advanceTimersByTimeAsync(1); // the 10 s wait runs out, the backoffs still run
    expect(await out).toHaveProperty('ip');
    expect(tried).toHaveLength(7);
  });

  it('S11 with less than floor + 50 ms left the wait cannot start', async () => {
    const route = newRoute({ fixed: [A, B] });
    const { tried, attempt } = fakeAttempt(() => 'connect');
    const err = await settle(route.send(callFor({ deadline: T0 + 90_040 }), attempt));
    expect(err).toBeInstanceOf(APIUnavailableError);
    expect(failureKind((err as Error).cause)).toBe('connect');
    expect(tried).toHaveLength(2);
  });

  it('S12 DNS gives nothing: by hostname, read again every 5 s', async () => {
    const lookup = vi.fn(async () => []);
    const route = newRoute({ fixed: undefined, lookup });
    const { tried, attempt } = fakeAttempt();
    await route.send(callFor(), attempt);
    await route.send(callFor(), attempt);
    expect(lookup).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(4_999);
    await route.send(callFor(), attempt);
    expect(lookup).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(1);
    await route.send(callFor(), attempt);
    expect(lookup).toHaveBeenCalledTimes(2);
    expect(tried).toEqual([undefined, undefined, undefined, undefined]);
  });

  it('S13 /nodes not served: DNS stays the source, refreshed every 30 s', async () => {
    const lookup = vi.fn(async () => [A, B]);
    const fetchNodes = vi.fn(async (): Promise<NodesAnswer> => 'not-served');
    const route = newRoute({ fixed: undefined, lookup, fetchNodes });
    const { tried, attempt } = fakeAttempt((_ip, n) => (n === 1 || n === 2 ? 'reset' : undefined));
    const call = () => settle(route.send(callFor({ sessionId: 'abc' }), attempt));
    const counts = async () => {
      await vi.advanceTimersByTimeAsync(0);
      return [fetchNodes.mock.calls.length, lookup.mock.calls.length];
    };
    await call();
    expect(await counts()).toEqual([0, 1]);
    vi.advanceTimersByTime(1_000);
    await call(); // reset: the first node is ejected until 6 s
    vi.advanceTimersByTime(4_000);
    await call(); // urgent refresh at 5 s: /nodes is not served, DNS is read; the second node is ejected until 10 s
    expect(await counts()).toEqual([1, 2]);
    vi.advanceTimersByTime(4_000);
    await call(); // a node is ejected, but /nodes is not served: no faster than 30 s
    expect(await counts()).toEqual([1, 2]);
    vi.advanceTimersByTime(26_000);
    await call();
    expect(await counts()).toEqual([2, 3]);
    expect(tried.every((ip) => ip === A || ip === B)).toBe(true);
  });

  it('S14 a /nodes list becomes the source and later answers merge', async () => {
    const lookup = vi.fn(async () => [A]);
    const answers: string[][] = [[A, B, C], [B, C], [B, C], [B, C]];
    const fetchNodes = vi.fn(async (): Promise<NodesAnswer> => answers.shift() ?? [B, C]);
    const route = newRoute({ fixed: undefined, lookup, fetchNodes });
    const { tried, attempt } = fakeAttempt();
    const onA = ['1', '2', '3', '4', '5', '6', '7', '8'].find((s) => first(s)[0] === A) as string;
    const notOnA = ['1', '2', '3', '4', '5', '6', '7', '8'].find((s) => first(s)[0] !== A) as string;
    await route.send(callFor({ sessionId: notOnA }), attempt);
    expect(tried).toEqual([A]);
    for (let i = 0; i < 4; i++) {
      vi.advanceTimersByTime(30_000);
      await route.send(callFor({ sessionId: onA }), attempt);
      await vi.advanceTimersByTimeAsync(0);
    }
    expect(lookup).toHaveBeenCalledTimes(1);
    await route.send(callFor({ sessionId: notOnA }), attempt);
    // A was in the set until its 3rd absence, then left.
    expect(tried).toEqual([A, A, A, A, A, first(notOnA, [B, C])[0]]);
    expect(first(notOnA)[0]).toBe(first(notOnA, [B, C])[0]);
  });

  it('S15 a /nodes answer ends a connect ejection and releases the queue', async () => {
    const lookup = vi.fn(async () => [A]);
    const fetchNodes = vi.fn(async (): Promise<NodesAnswer> => [A]);
    const route = newRoute({ fixed: undefined, lookup, fetchNodes });
    const { tried, attempt } = fakeAttempt((_ip, n) => (n === 1 ? 'connect' : undefined));
    await route.send(callFor(), attempt);
    vi.advanceTimersByTime(3_000);
    const queued = settle(route.send(callFor(), attempt)); // A refuses until 8 s
    await vi.advanceTimersByTimeAsync(2_000);
    expect(tried).toHaveLength(2);
    const second = settle(route.send(callFor(), attempt)); // at 5 s: the urgent refresh asks A
    await vi.advanceTimersByTimeAsync(0);
    expect(fetchNodes).toHaveBeenCalledWith(A);
    expect(await queued).toEqual({ ip: A });
    expect(await second).toEqual({ ip: A });
    expect(Date.now()).toBe(T0 + 5_000);
  });

  it('S16 no failover under the floor; the first send is exempt', async () => {
    const route = newRoute();
    const { tried, attempt } = fakeAttempt(() => 'connect');
    const err = await settle(route.send(callFor({ deadline: T0 + 89_000 }), attempt));
    expect(err).toBeInstanceOf(APIUnavailableError);
    expect(failureKind((err as Error).cause)).toBe('connect');
    expect(tried).toHaveLength(1);
    const later = await settle(route.send(callFor({ deadline: T0 + 89_000, firstSend: false }), attempt));
    expect(later).toBeInstanceOf(APIUnavailableError);
    expect(tried).toHaveLength(1);
  });

  it('S18 a retry is a new send with its own failover', async () => {
    const route = newRoute();
    const order = first('abc');
    const { tried, attempt } = fakeAttempt((ip, n) => (n === 0 ? 'reset' : ip === order[1] ? 'connect' : undefined));
    const deadline = Date.now() + 95_000;
    let previous: unknown;
    const out = await withRetries(
      1,
      (n) => route.send({ sessionId: 'abc', deadline, firstSend: n === 0, previous }, attempt),
      (err) => ((previous = err), 0),
    );
    expect(out).toEqual({ ip: order[2] });
    expect(tried).toEqual(order);
  });

  it('an abort ends a queued call with the abort reason', async () => {
    const route = newRoute({ fixed: [A] });
    const controller = new AbortController();
    const { attempt } = fakeAttempt(() => 'connect');
    const out = settle(route.send(callFor({ signal: controller.signal }), attempt));
    await vi.advanceTimersByTimeAsync(0);
    controller.abort(new Error('stop'));
    expect(((await out) as Error).message).toBe('stop');
  });
});

describe('S17 when routing applies', () => {
  let server: FakeServer;
  beforeAll(async () => {
    server = await startFakeServer();
  });
  afterAll(() => server.close());

  const port = () => new URL(server.url).port;

  it('given nodes route over http, with the base host in Host', async () => {
    server.reply(targetReply('ok'));
    const client = new DoubleCrawl({ apiKey: 'k', baseUrl: `http://api.test:${port()}`, nodes: ['127.0.0.1'] });
    expect((await client.fetch('https://example.com/')).text()).toBe('ok');
    expect(server.received[0]?.headers.host).toBe(`api.test:${port()}`);
  });

  it('an empty list goes by hostname', async () => {
    server.reply(targetReply('ok'));
    const client = new DoubleCrawl({ apiKey: 'k', baseUrl: server.url, nodes: [] });
    expect((await client.fetch('https://example.com/')).text()).toBe('ok');
  });

  it('a proxy goes by hostname, nodes or not', async () => {
    const options = (httpGlobalAgent as unknown as { options: Record<string, unknown> }).options;
    const before = options.proxyEnv;
    options.proxyEnv = { HTTP_PROXY: 'http://proxy.invalid:1' };
    try {
      expect(proxied(new URL(server.url))).toBe(true);
      server.reply(targetReply('ok'));
      const client = new DoubleCrawl({ apiKey: 'k', baseUrl: server.url, nodes: ['192.0.2.1'] });
      expect((await client.fetch('https://example.com/')).text()).toBe('ok');
    } finally {
      options.proxyEnv = before;
    }
    expect(proxied(new URL(server.url))).toBe(false);
  });

  it('nodes must be IPv4 addresses', () => {
    for (const nodes of [['::1'], ['01.2.3.4'], 'x', [1]]) {
      expect(() => new DoubleCrawl({ nodes: nodes as string[] })).toThrow(ConfigurationError);
    }
  });
});

describe('send to a node', () => {
  it('connects to the IP with SNI and certificate check for the base host', async () => {
    const server = createTlsServer({ cert, key }, (req, res) => {
      res.end(`${(req.socket as TLSSocket & { servername?: string }).servername} ${req.headers.host}`);
    });
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address() as AddressInfo;
    const agent = new HttpsAgent({ ca: cert });
    const get = (host: string) =>
      send({ url: new URL(`https://${host}:${port}/`), method: 'GET', headers: {} }, Date.now() + 5_000, undefined, {
        ip: '127.0.0.1',
        agent,
        connectTimeoutMs: 5_000,
      });
    try {
      expect((await get('api.test')).body.toString()).toBe(`api.test api.test:${port}`);
      const err = await settle(get('other.test'));
      expect(err).toBeInstanceOf(APIConnectionError);
      expect(failureKind(err)).toBe('connect');
    } finally {
      agent.destroy();
      server.close();
    }
  });

  it('checks the certificate against an IP-literal base host, not the node IP', async () => {
    const getWith = async (serverCert: string, serverKey: string) => {
      const server = createTlsServer({ cert: serverCert, key: serverKey }, (_req, res) => res.end('ok'));
      await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
      const { port } = server.address() as AddressInfo;
      const agent = new HttpsAgent({ ca: [certIp1, certIp2] });
      try {
        return await settle(
          send({ url: new URL(`https://127.0.0.2:${port}/`), method: 'GET', headers: {} }, Date.now() + 5_000, undefined, {
            ip: '127.0.0.1',
            agent,
          }),
        );
      } finally {
        agent.destroy();
        server.close();
      }
    };
    const wrong = await getWith(certIp1, keyIp1); // valid for the node IP only
    expect(wrong).toBeInstanceOf(APIConnectionError);
    expect(failureKind(wrong)).toBe('connect');
    expect(((await getWith(certIp2, keyIp2)) as { body: Buffer }).body.toString()).toBe('ok');
  });

  it('classifies a refused connect, a drop after the request and a timeout', async () => {
    const server = await startFakeServer();
    const url = new URL('request', server.url);
    const port = new URL(server.url).port;
    const req = (u: URL) => ({ url: u, method: 'GET', headers: {} });
    try {
      server.reply({ status: 200, body: 'x', breakOff: true });
      expect(failureKind(await settle(send(req(url), Date.now() + 5_000, undefined, { ip: '127.0.0.1' })))).toBe('reset');
      server.reply({ status: 200, delayMs: Infinity });
      expect(failureKind(await settle(send(req(url), Date.now() + 200, undefined, { ip: '127.0.0.1' })))).toBe('timeout');
    } finally {
      await server.close();
    }
    const closed = new URL(`http://api.test:${port}/`);
    expect(failureKind(await settle(send(req(closed), Date.now() + 5_000, undefined, { ip: '127.0.0.1' })))).toBe('connect');
  });
});

describe('retry of an unavailable call', () => {
  const config = (route: Pick<Route, 'send'>, baseUrl = 'https://api.test') => ({
    apiKey: 'k',
    baseUrl: new URL(baseUrl),
    timeoutMs: 200_000,
    maxRetries: 1,
    userAgent: 'test',
    route: route as Route,
  });
  /** A route over one node whose every send fails `unavailable`, caused by `cause` or by the node's own error. */
  const failingRoute = (cause?: () => unknown) => {
    const route = {
      sends: 0,
      send: async <T>(_call: RouteCall, attempt: (ip: string | undefined) => Promise<T>): Promise<T> => {
        route.sends++;
        if (cause) throw new APIUnavailableError('could not connect to api.doublecrawl.com: none usable; retry later', { cause: cause() });
        try {
          return await attempt('127.0.0.1');
        } catch (err) {
          throw new APIUnavailableError('could not connect to api.doublecrawl.com: none usable; retry later', { cause: err });
        }
      },
    };
    return route;
  };
  const connectError = (code?: string) => withKind(new APIConnectionError('x', { cause: Object.assign(new Error(code), { code }) }), 'connect');

  it('is retried for POST when the last node refused the connect', async () => {
    const route = failingRoute(() => connectError('ECONNREFUSED'));
    await settle(fetchPage(config(route), 'https://example.com/', { method: 'POST' }));
    expect(route.sends).toBe(2);
  });

  it('is not retried for POST when the last node timed out connecting', async () => {
    const route = failingRoute(() => connectError());
    expect(await settle(fetchPage(config(route), 'https://example.com/', { method: 'POST' }))).toBeInstanceOf(
      APIUnavailableError,
    );
    expect(route.sends).toBe(1);
  });

  it('a rejected certificate is never retried, routed or not', async () => {
    const server = createTlsServer({ cert, key }, (_req, res) => res.end('ok'));
    let connections = 0;
    server.on('connection', () => connections++);
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address() as AddressInfo;
    try {
      const route = failingRoute();
      const routed = await settle(fetchPage(config(route, `https://api.test:${port}`), 'https://example.com/'));
      expect(routed).toBeInstanceOf(APIUnavailableError);
      expect(route.sends).toBe(1);
      expect(connections).toBe(1);
      const client = new DoubleCrawl({ apiKey: 'k', baseUrl: `https://127.0.0.1:${port}`, maxRetries: 1, timeoutMs: 200_000 });
      const direct = await settle(client.fetch('https://example.com/'));
      expect(direct).toBeInstanceOf(APIConnectionError);
      expect(connections).toBe(2);
    } finally {
      server.close();
    }
  });
});

describe('node pools', () => {
  it('are kept apart for clients with different base hosts', async () => {
    let connections = 0;
    const server = createHttpServer((_req, res) => {
      res.writeHead(200, ['X-DD-Answered-By', 'target', 'X-DD-Target-Outcome', 'delivered', 'X-DD-Request-Id', 'r']);
      res.end('ok');
    });
    server.on('connection', () => connections++);
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address() as AddressInfo;
    try {
      for (const host of ['127.0.0.2', '127.0.0.3']) {
        const client = new DoubleCrawl({ apiKey: 'k', baseUrl: `http://${host}:${port}`, nodes: ['127.0.0.1'] });
        expect((await client.fetch('https://example.com/')).text()).toBe('ok');
      }
      expect(connections).toBe(2);
    } finally {
      server.closeAllConnections();
      server.close();
    }
  });
});
