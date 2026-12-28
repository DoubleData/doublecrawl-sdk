import { readFileSync } from 'node:fs';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import * as sdk from '../src/index.js';
import { DoubleCrawl, Page, type FetchOptions } from '../src/index.js';
import { hasContract, readContract } from './support/contract.js';
import { startFakeServer, targetReply, type FakeServer } from './support/fake-server.js';

interface Case {
  name: string;
  request: { method: string; path: string; token: boolean; headers?: Record<string, string>; body?: string };
  response: { status: number; headers: [string, string][]; bodyBase64: string };
  expect: Record<string, unknown> & { answeredBy: string; requestId: string | null };
}

const fixtures: { cases: Case[] } = hasContract ? readContract('fixtures.json') : { cases: [] };
const ID = /^[A-Za-z0-9._-]{1,128}$/;
const KEY = 'ddr_test_key';
const replayed = fixtures.cases.filter((c) => c.request.path === '/request' && c.request.method === 'POST');

const errorClass = (status: number, code: unknown) => {
  if ([400, 404, 405, 408, 413, 422].includes(status)) return sdk.BadRequestError;
  if (status === 401) return sdk.AuthenticationError;
  if (status === 402) return code === 'credits_exhausted' ? sdk.InsufficientCreditsError : sdk.LimitReachedError;
  if (status === 403 && code === 'target_blocked') return sdk.TargetBlockedError;
  if (status === 403) return sdk.PermissionDeniedError;
  if (status === 429) return sdk.RateLimitError;
  if (status === 502 && code === 'target_unreached') return sdk.TargetUnreachedError;
  if (status >= 500) return sdk.ServerError;
  return sdk.APIError;
};

type Target = Pick<FetchOptions, 'format' | 'content'> & { url: string; method: string; headers: Record<string, string[]> };

function parseTarget(body: string | undefined): Target | null {
  try {
    const parsed = JSON.parse(body ?? '') as Record<string, unknown>;
    if (typeof parsed !== 'object' || parsed === null || 'expect' in parsed) return null;
    return parsed as Target;
  } catch {
    return null;
  }
}

let server: FakeServer;
let client: DoubleCrawl;

beforeAll(async () => {
  server = await startFakeServer();
  client = new DoubleCrawl({ apiKey: KEY, baseUrl: server.url, maxRetries: 0 });
});
afterAll(() => server.close());

describe.skipIf(!hasContract)('contract replay', () => {
  it.each(replayed.map((c) => [c.name, c] as const))('%s', async (_name, c) => {
    server.reply({
      status: c.response.status,
      headers: c.response.headers,
      body: Buffer.from(c.response.bodyBase64, 'base64'),
    });
    const target = parseTarget(c.request.body);
    const requestId = c.request.headers?.['X-DD-Request-Id'];
    const sessionId = c.request.headers?.['X-DD-Session-Id'];
    const idsValid = requestId !== undefined && ID.test(requestId) && (sessionId === undefined || ID.test(sessionId));
    // A format or content the SDK would refuse is left out, so the service's own answer to it is replayed.
    const formatValid =
      [undefined, 'raw', 'markdown'].includes(target?.format) &&
      (target?.content === undefined || target.content === 'full' || (target.content === 'main' && target.format === 'markdown'));
    const options: FetchOptions = {
      method: target?.method ?? 'GET',
      headers: target?.headers ?? {},
      ...(formatValid && { format: target?.format, content: target?.content }),
      ...(requestId !== undefined && ID.test(requestId) && { requestId }),
      ...(sessionId !== undefined && { sessionId: ID.test(sessionId) ? sessionId : 'client-chosen' }),
    };

    let result: Page | unknown;
    try {
      result = await client.fetch(target?.url ?? 'https://example.com/', options);
    } catch (err) {
      result = err;
    }

    expect(server.received).toHaveLength(1);
    if (target && idsValid && formatValid && c.request.token) {
      const sent = server.received[0]!;
      // The fixtures predate headerOrder: the SDK adds it in the order the headers were given.
      const names = Object.keys(target.headers);
      expect(JSON.parse(sent.body.toString('utf8'))).toEqual({ ...target, ...(names.length > 0 && { headerOrder: names }) });
      expect(sent.headers['x-dd-request-id']).toBe(requestId);
      expect(sent.headers['x-dd-session-id']).toBe(sessionId);
      expect(sent.headers.authorization).toBe(`Bearer ${KEY}`);
    }

    const e = c.expect;
    if (e.answeredBy === 'target') {
      expect((result as object).constructor).toBe(Page);
      const page = result as Page;
      expect(page.outcome).toBe(e.targetOutcome);
      expect(page.requestId).toBe(e.requestId);
      const encoding = c.response.headers.find(([n]) => n.toLowerCase() === 'content-encoding')?.[1];
      if (encoding === 'br' || encoding === 'zstd') {
        expect(Buffer.from(page.body)).toEqual(Buffer.from(c.response.bodyBase64, 'base64'));
        expect(page.headers.get('content-encoding')).toBe(encoding);
      } else if (e.bodyText !== undefined) {
        expect(page.text()).toBe(e.bodyText);
      }
      if ('sessionId' in e) expect(page.sessionId).toBe(e.sessionId);
      if ('sessionState' in e) expect(page.sessionState).toBe(e.sessionState);
      if ('finalUrl' in e) expect(page.finalUrl).toBe(e.finalUrl);
      if ('redirects' in e) expect(page.redirects).toBe(e.redirects);
      if ('retryAfterMs' in e) expect(page.retryAfterMs).toBe(e.retryAfterMs);
      expect(page.format).toBe(e.format ?? null);
      expect(page.formatReason).toBe(e.formatReason ?? null);
    } else {
      expect((result as object).constructor).toBe(errorClass(c.response.status, e.code));
      const err = result as sdk.APIError;
      expect(err.code).toBe(e.code);
      expect(err.status).toBe(c.response.status);
      // A null requestId marks a case whose own id was rejected: the service's generated id is reported instead.
      const answerId = c.response.headers.find(([n]) => n.toLowerCase() === 'x-dd-request-id')?.[1];
      expect(err.requestId).toBe(e.requestId ?? answerId);
      expect(err.requestId).toBeTruthy();
      if ('retryAfterMs' in e) expect(err.retryAfterMs).toBe(e.retryAfterMs);
    }
  });
});

describe('request', () => {
  const last = () => server.received.at(-1)!;
  const sentBody = () => last().body.toString('utf8');

  it('request body shape', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/');
    expect(sentBody()).toBe('{"url":"https://example.com/","method":"GET","headers":{}}');
    expect(last().method).toBe('POST');
    expect(last().path).toBe('/request');
    expect(last().headers['content-type']).toBe('application/json');
    expect(last().headers['x-dd-request-id']).toMatch(/^[0-9a-f]{32}$/);
    expect(last().headers['x-dd-session-id']).toBeUndefined();

    await client.fetch('https://example.com/a', {
      method: 'post',
      headers: { 'X-One': 'a' },
      body: 'héllo',
      country: 'DE',
      sessionId: 's-1',
      redirect: 'manual',
      requestId: 'r-1',
    });
    expect(sentBody()).toBe(
      '{"url":"https://example.com/a","method":"POST","headers":{"X-One":["a"]},"headerOrder":["X-One"],' +
        `"body":"${Buffer.from('héllo').toString('base64')}","country":"de","redirect":"manual"}`,
    );
    expect(last().headers['x-dd-session-id']).toBe('s-1');
    expect(last().headers['x-dd-request-id']).toBe('r-1');

    await client.fetch('https://example.com/', { format: 'markdown', content: 'main' });
    expect(sentBody()).toBe(
      '{"url":"https://example.com/","method":"GET","headers":{},"format":"markdown","content":"main"}',
    );

    await client.fetch('https://example.com/', { redirect: 'follow', body: new Uint8Array([0, 255]) });
    expect(sentBody()).toBe('{"url":"https://example.com/","method":"GET","headers":{},"body":"AP8="}');

    const bytes = new Uint8Array([9, 0, 255, 7]);
    for (const body of [bytes.buffer, new DataView(bytes.buffer, 1, 2)]) {
      await client.fetch('https://example.com/', { body });
      expect(JSON.parse(sentBody()).body).toBe(Buffer.from(body instanceof DataView ? [0, 255] : bytes).toString('base64'));
    }
  });

  it('an empty method sends GET', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/', { method: '' });
    expect(JSON.parse(sentBody()).method).toBe('GET');
  });

  it('sends a non-ascii url exactly as given', async () => {
    server.reply(targetReply('ok'));
    const url = 'https://bücher.example/ścieżka';
    await client.fetch(url);
    expect(last().body.equals(Buffer.from(`{"url":"${url}","method":"GET","headers":{}}`))).toBe(true);
  });

  it('multi-value headers sent in order', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/', { headers: { Accept: ['text/html', 'application/json'] } });
    expect(JSON.parse(sentBody()).headers).toEqual({ Accept: ['text/html', 'application/json'] });

    await client.fetch('https://example.com/', {
      headers: [
        ['Cookie', 'a=1'],
        ['X-Other', 'x'],
        ['Cookie', 'b=2'],
      ],
    });
    expect(JSON.parse(sentBody()).headers).toEqual({ Cookie: ['a=1', 'b=2'], 'X-Other': ['x'] });

    await client.fetch('https://example.com/', { headers: new Headers([['X-One', 'a'], ['Authorization', 'x']]) });
    expect(JSON.parse(sentBody()).headers).toEqual({ authorization: ['x'], 'x-one': ['a'] });

    await client.fetch('https://example.com/', { headers: new Map([['Cookie', 'a=1'], ['X-Other', 'x']]) });
    expect(JSON.parse(sentBody()).headers).toEqual({ Cookie: ['a=1'], 'X-Other': ['x'] });
  });

  it('header order sent as given', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/', {
      headers: [
        ['X-Zeta', 'z'],
        ['Cookie', 'a=1'],
        ['Accept', 'text/html'],
        ['Cookie', 'b=2'],
        ['42', 'n'],
      ],
    });
    expect(JSON.parse(sentBody()).headerOrder).toEqual(['X-Zeta', 'Cookie', 'Accept', '42']);

    await client.fetch('https://example.com/', { headers: { 'X-Zeta': 'z', Cookie: ['a=1', 'b=2'], Accept: 'a' } });
    expect(JSON.parse(sentBody()).headerOrder).toEqual(['X-Zeta', 'Cookie', 'Accept']);

    const many = Array.from({ length: 70 }, (_, i) => [`X-H${i}`, 'v'] as [string, string]);
    await client.fetch('https://example.com/', { headers: many });
    expect(JSON.parse(sentBody()).headerOrder).toEqual(many.slice(0, 64).map(([name]) => name));
    expect(Object.keys(JSON.parse(sentBody()).headers)).toHaveLength(70);

    await client.fetch('https://example.com/', { headers: {} });
    expect(JSON.parse(sentBody())).not.toHaveProperty('headerOrder');
    await client.fetch('https://example.com/');
    expect(JSON.parse(sentBody())).not.toHaveProperty('headerOrder');
  });

  it('no accept-encoding by default', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/');
    expect(last().headers['accept-encoding']).toBeUndefined();
    expect(JSON.parse(sentBody()).headers).toEqual({});
  });

  it('user agent', async () => {
    const { version } = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')) as {
      version: string;
    };
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/');
    expect(last().headers['user-agent']).toBe(`doublecrawl-sdk-node/${version}`);
  });

  it('missing api key configuration error', async () => {
    const saved = process.env.DOUBLECRAWL_API_KEY;
    delete process.env.DOUBLECRAWL_API_KEY;
    try {
      server.reply(targetReply('ok'));
      const keyless = new DoubleCrawl({ baseUrl: server.url });
      await expect(keyless.fetch('https://example.com/')).rejects.toThrow(sdk.ConfigurationError);
      const empty = new DoubleCrawl({ apiKey: '', baseUrl: server.url });
      await expect(empty.fetch('https://example.com/')).rejects.toThrow(sdk.ConfigurationError);
      expect(server.received).toHaveLength(0);
    } finally {
      if (saved !== undefined) process.env.DOUBLECRAWL_API_KEY = saved;
    }
  });

  it('api key option wins over the environment', async () => {
    const saved = process.env.DOUBLECRAWL_API_KEY;
    process.env.DOUBLECRAWL_API_KEY = 'ddr_from_env';
    try {
      server.reply(targetReply('ok'));
      await new DoubleCrawl({ apiKey: 'ddr_from_option', baseUrl: server.url }).fetch('https://example.com/');
      expect(last().headers.authorization).toBe('Bearer ddr_from_option');
    } finally {
      if (saved === undefined) delete process.env.DOUBLECRAWL_API_KEY;
      else process.env.DOUBLECRAWL_API_KEY = saved;
    }
  });

  it('env api key used', async () => {
    const saved = process.env.DOUBLECRAWL_API_KEY;
    process.env.DOUBLECRAWL_API_KEY = 'ddr_from_env';
    try {
      server.reply(targetReply('ok'));
      await new DoubleCrawl({ baseUrl: server.url }).fetch('https://example.com/');
      expect(last().headers.authorization).toBe('Bearer ddr_from_env');
      await new DoubleCrawl({ apiKey: '', baseUrl: server.url }).fetch('https://example.com/');
      expect(last().headers.authorization).toBe('Bearer ddr_from_env');
    } finally {
      if (saved === undefined) delete process.env.DOUBLECRAWL_API_KEY;
      else process.env.DOUBLECRAWL_API_KEY = saved;
    }
  });
});
