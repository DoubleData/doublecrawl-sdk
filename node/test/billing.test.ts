import { setTimeout as sleep } from 'node:timers/promises';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import {
  APIConnectionError,
  APITimeoutError,
  AuthenticationError,
  ConfigurationError,
  DoubleCrawl,
  DoubleCrawlError,
  PermissionDeniedError,
  RateLimitError,
  ValidationError,
} from '../src/index.js';
import { hasContract, readContract } from './support/contract.js';
import { startFakeServer, type FakeServer, type Reply } from './support/fake-server.js';

vi.mock('node:timers/promises', async (original) => {
  const actual = await original<typeof import('node:timers/promises')>();
  return { ...actual, setTimeout: vi.fn(actual.setTimeout) };
});

const KEY = 'dcb_secret_billing_key';
let server: FakeServer;
let client: DoubleCrawl;

interface Recorded {
  status: number;
  headers: [string, string][];
  body: Record<string, unknown>;
}

const recorded = (name: string): Recorded => readContract(`billing/${name}.json`);
const answer = ({ status, headers, body }: Recorded): Reply => ({ status, headers, body: JSON.stringify(body) });
const fixture = (name: string): Reply => answer(recorded(name));
const last = () => server.received.at(-1)!;

beforeAll(async () => {
  server = await startFakeServer();
  client = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: `${server.url}/api/v1` });
});
afterAll(() => server.close());

describe.skipIf(!hasContract)('billing', () => {
  it('balance', async () => {
    server.reply(fixture('balance'));
    const balance = await client.billing.balance();
    expect(last().method).toBe('GET');
    expect(last().path).toBe('/api/v1/balance');
    expect(last().headers.authorization).toBe(`Bearer ${KEY}`);
    expect(last().headers['user-agent']).toMatch(/^doublecrawl-sdk-node\//);
    expect(balance.total).toBe(600);
    expect(balance.lots).toHaveLength(2);
    expect(balance.lots[0]).toEqual({
      id: '139672ad-e90f-4a9c-8db4-af3a4fbc4287',
      source: 'bonus_2fa',
      amount: 100,
      remaining: 100,
      expiresAt: new Date('2027-02-08T15:47:44.669Z'),
      createdAt: new Date('2026-11-10T15:47:44.669Z'),
    });
    expect(balance.lots[1]!.expiresAt).toBeNull();
  });

  it('usage', async () => {
    server.reply(fixture('usage'));
    const usage = await client.billing.usage();
    expect(usage.from).toBe('2026-11-03');
    expect(usage.to).toBe('2026-12-03');
    expect(usage.by).toBe('key');
    expect(usage.items[0]).toEqual({
      keyId: '261b9833168d2c13',
      agentId: null,
      name: 'test',
      day: null,
      requests: 42,
      credits: 42,
    });
    expect(usage.items[1]!.agentId).toBe('a7c41e0b92d35f68');
    expect(usage.totals).toEqual({ requests: 49, credits: 51 });
  });

  it('usage by day', async () => {
    server.reply(fixture('usage-by-day'));
    const err = await client.billing.usage({ byDay: true }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(DoubleCrawlError);
    expect((err as Error).message).toContain('9007199254740993');

    const safe = recorded('usage-by-day');
    safe.body.totals = { requests: 5, credits: '7' };
    server.reply(answer(safe));
    const usage = await client.billing.usage({ byDay: true });
    expect(usage.by).toBe('day');
    expect(usage.items.map((item) => [item.day, item.credits])).toEqual([
      ['2026-11-30', 3],
      ['2026-12-01', 4],
    ]);
    expect(usage.totals).toEqual({ requests: 5, credits: 7 });
  });

  it('invoices pagination', async () => {
    server.reply(fixture('invoices'));
    const first = await client.billing.invoices();
    expect(last().path).toBe('/api/v1/invoices');
    expect(first.nextCursor).toBe('in_2NfQxL8');
    expect(first.items[0]).toEqual({
      id: 'in_1QaB2cD3eF4gH5iJ',
      date: new Date('2026-11-15T10:02:11.000Z'),
      number: 'DC-0002',
      description: 'Credits top-up',
      amountCents: 4900,
      status: 'paid',
      pdfUrl: 'https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ.pdf',
      hostedUrl: 'https://pay.example.com/invoices/in_1QaB2cD3eF4gH5iJ',
    });
    expect(first.items[1]!.number).toBeNull();

    server.reply(fixture('invoices-page2'));
    const second = await client.billing.invoices({ cursor: first.nextCursor! });
    expect(last().path).toBe('/api/v1/invoices?cursor=in_2NfQxL8');
    expect(second.items.map((invoice) => invoice.status)).toEqual(['refunded']);
    expect(second.nextCursor).toBeNull();
  });

  it('keys', async () => {
    server.reply(fixture('keys'));
    const keys = await client.billing.keys();
    expect(last().path).toBe('/api/v1/keys');
    expect(keys).toHaveLength(2);
    expect(keys[0]).toEqual({
      id: '261b9833168d2c13',
      name: 'test',
      owner: 'dev@example.com',
      status: 'active',
      createdAt: new Date('2026-11-10T16:02:31.118Z'),
      lastUsedAt: new Date('2026-12-01T09:14:05.402Z'),
    });
    expect(keys[1]!.lastUsedAt).toBeNull();
  });

  it('agents', async () => {
    server.reply(fixture('agents'));
    const agents = await client.billing.agents();
    expect(last().path).toBe('/api/v1/agents');
    expect(agents[0]).toEqual({
      id: 'a7c41e0b92d35f68',
      name: 'Claude Code',
      client: 'claude-code',
      owner: 'dev@example.com',
      status: 'active',
      createdAt: new Date('2026-11-12T11:20:00.000Z'),
      lastUsedAt: new Date('2026-12-01T17:45:09.881Z'),
    });
    expect(agents[1]).toMatchObject({ owner: null, status: 'revoked', lastUsedAt: null });
  });

  it('problem maps to errors', async () => {
    server.reply(fixture('problem-401'));
    const unauthorized = (await client.billing.balance().catch((e: unknown) => e)) as AuthenticationError;
    expect(unauthorized).toBeInstanceOf(AuthenticationError);
    expect(unauthorized.code).toBe('invalid_billing_key');
    expect(unauthorized.status).toBe(401);
    expect(unauthorized.message).toBe(
      'Invalid Billing API key: Send Authorization: Bearer dcb_… with an active Billing API key. (status 401, code invalid_billing_key)',
    );
    expect(unauthorized.requestId).toBeNull();
    expect(String(unauthorized)).not.toContain(KEY);
    expect(server.received).toHaveLength(1);

    server.reply(fixture('problem-403'));
    const forbidden = (await client.billing.keys().catch((e: unknown) => e)) as PermissionDeniedError;
    expect(forbidden).toBeInstanceOf(PermissionDeniedError);
    expect(forbidden.code).toBe('insufficient_scope');
    expect(server.received).toHaveLength(1);

    server.reply(fixture('problem-429'));
    const limited = (await client.billing.agents().catch((e: unknown) => e)) as RateLimitError;
    expect(limited).toBeInstanceOf(RateLimitError);
    expect(limited.code).toBe('rate_limited');
    expect(limited.retryAfterMs).toBe(1000);
    expect(server.received).toHaveLength(2);
  });

  it('retry after honoured', async () => {
    const now = recorded('problem-429');
    now.headers = [['retry-after', '0']];
    server.reply(answer(now), fixture('balance'));
    const started = Date.now();
    const balance = await client.billing.balance();
    expect(Date.now() - started).toBeLessThan(500);
    expect(balance.total).toBe(600);
    expect(server.received).toHaveLength(2);
  });

  it('a wait that would pass the deadline is not taken', async () => {
    const later = recorded('problem-429');
    later.headers = [['retry-after', '120']];
    server.reply(answer(later), fixture('balance'));
    const err = (await client.billing.balance().catch((e: unknown) => e)) as RateLimitError;
    expect(err).toBeInstanceOf(RateLimitError);
    expect(err.retryAfterMs).toBe(120_000);
    expect(server.received).toHaveLength(1);
  });

  it('503 is retried', async () => {
    const unavailable = recorded('problem-429');
    unavailable.status = 503;
    unavailable.headers = [['retry-after', '0']];
    unavailable.body = { ...unavailable.body, status: 503, code: 'unavailable' };
    server.reply(answer(unavailable), fixture('balance'));
    expect((await client.billing.balance()).total).toBe(600);
    expect(server.received).toHaveLength(2);
  });

  it('waits 1 s then 2 s without Retry-After', async () => {
    const twice = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: `${server.url}/api/v1`, maxRetries: 2 });
    const limited = recorded('problem-429');
    limited.headers = [];
    server.reply(answer(limited), answer(limited), fixture('balance'));
    vi.mocked(sleep).mockClear().mockImplementation(() => Promise.resolve() as never);
    try {
      expect((await twice.billing.balance()).total).toBe(600);
      expect(vi.mocked(sleep).mock.calls.map(([ms]) => ms)).toEqual([1000, 2000]);
    } finally {
      vi.mocked(sleep).mockReset();
    }
    expect(server.received).toHaveLength(3);
  });

  it('a wait is not taken without a second left for the next attempt', async () => {
    const tight = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: `${server.url}/api/v1`, billingTimeoutMs: 1500 });
    server.reply(fixture('problem-429'), fixture('balance'));
    await expect(tight.billing.balance()).rejects.toThrow(RateLimitError);
    expect(server.received).toHaveLength(1);
  });

  it('a long Retry-After is capped at 30 s', async () => {
    const patient = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: `${server.url}/api/v1`, billingTimeoutMs: 60_000 });
    const later = recorded('problem-429');
    later.headers = [['retry-after', '120']];
    server.reply(answer(later), fixture('balance'));
    vi.mocked(sleep).mockClear().mockImplementationOnce(() => Promise.resolve() as never);
    expect((await patient.billing.balance()).total).toBe(600);
    expect(vi.mocked(sleep).mock.calls[0]![0]).toBe(30_000);
    expect(server.received).toHaveLength(2);
  });

  it('a retry-after that is signed, fractional, negative or too large counts as absent', async () => {
    const values = ['-1', '+4', '1.5', '99999999999999999999', '9007199254741'];
    const limited = recorded('problem-429');
    for (const value of values) {
      limited.headers = [['retry-after', value]];
      server.reply(answer(limited), fixture('balance'));
      vi.mocked(sleep).mockClear().mockImplementationOnce(() => Promise.resolve() as never);
      expect((await client.billing.balance()).total).toBe(600);
      expect(vi.mocked(sleep).mock.calls[0]![0], value).toBe(1000);

      const noRetry = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: `${server.url}/api/v1`, maxRetries: 0 });
      server.reply(answer(limited));
      const err = (await noRetry.billing.balance().catch((e: unknown) => e)) as RateLimitError;
      expect(err.retryAfterMs, value).toBeNull();
    }
    vi.mocked(sleep).mockReset();
  });

  it('credits that arrive as unsafe or fractional numbers are rejected', async () => {
    for (const total of ['9007199254740993', '1.5']) {
      server.reply({ status: 200, body: `{"total":${total},"lots":[]}` });
      await expect(client.billing.balance()).rejects.toThrow(DoubleCrawlError);
    }
    server.reply({ status: 200, body: '{"total":7,"lots":[]}' });
    expect((await client.billing.balance()).total).toBe(7);
  });

  it('timestamps that are not ISO 8601 are rejected', async () => {
    for (const createdAt of ['"Nov 10 2026"', '"2026-11-10"', '1762790000000']) {
      const body = `{"items":[{"id":"k","name":"n","owner":"o","status":"active","createdAt":${createdAt},"lastUsedAt":null}]}`;
      server.reply({ status: 200, body });
      await expect(client.billing.keys()).rejects.toThrow(DoubleCrawlError);
    }
  });

  it('a 2xx answer of the wrong shape is a connection error', async () => {
    const calls = [
      () => client.billing.balance(),
      () => client.billing.usage(),
      () => client.billing.invoices(),
      () => client.billing.keys(),
      () => client.billing.agents(),
    ];
    for (const body of ['null', '[]', '{}', '{"items":null,"lots":null}', '{"items":[null],"lots":[1]}']) {
      for (const call of calls) {
        server.reply({ status: 200, body });
        await expect(call()).rejects.toThrow(APIConnectionError);
      }
    }
  });

  it('missing key configuration error', async () => {
    const saved = process.env.DOUBLECRAWL_BILLING_KEY;
    delete process.env.DOUBLECRAWL_BILLING_KEY;
    try {
      server.reply(fixture('balance'));
      const keyless = new DoubleCrawl({ billingBaseUrl: server.url });
      await expect(keyless.billing.balance()).rejects.toThrow(ConfigurationError);
      expect(server.received).toHaveLength(0);

      await expect(new DoubleCrawl({ billingKey: '', billingBaseUrl: server.url }).billing.balance()).rejects.toThrow(
        ConfigurationError,
      );
      expect(server.received).toHaveLength(0);

      process.env.DOUBLECRAWL_BILLING_KEY = 'dcb_from_env';
      await new DoubleCrawl({ billingKey: '', billingBaseUrl: server.url }).billing.balance();
      expect(last().headers.authorization).toBe('Bearer dcb_from_env');
      await new DoubleCrawl({ billingBaseUrl: server.url }).billing.balance();
      expect(last().headers.authorization).toBe('Bearer dcb_from_env');
    } finally {
      if (saved === undefined) delete process.env.DOUBLECRAWL_BILLING_KEY;
      else process.env.DOUBLECRAWL_BILLING_KEY = saved;
    }
  });

  it('rejects a billing base url that is not absolute http(s) at construction', () => {
    for (const billingBaseUrl of ['not a url', 'ftp://example.com', '/relative']) {
      expect(() => new DoubleCrawl({ billingKey: KEY, billingBaseUrl })).toThrow(ConfigurationError);
    }
  });
});

describe.skipIf(!hasContract)('usage query params', () => {
  it('formats from and to and sends by=day only when asked', async () => {
    server.reply(fixture('usage'));
    await client.billing.usage({ byDay: false });
    expect(last().path).toBe('/api/v1/usage');

    await client.billing.usage({ from: '2026-11-01', to: new Date(Date.UTC(2026, 11, 2, 23, 59)) });
    expect(last().path).toBe('/api/v1/usage?from=2026-11-01&to=2026-12-02');

    await client.billing.usage({ to: '2026-12-02', byDay: true });
    expect(last().path).toBe('/api/v1/usage?to=2026-12-02&by=day');
  });

  it('rejects dates that are not YYYY-MM-DD', async () => {
    server.reply(fixture('usage'));
    await expect(client.billing.usage({ from: '1 Nov 2026' })).rejects.toThrow(ValidationError);
    await expect(client.billing.usage({ to: new Date(NaN) })).rejects.toThrow(ValidationError);
    expect(server.received).toHaveLength(0);
  });
});

describe('timeout', () => {
  it('raises APITimeoutError after billingTimeoutMs', async () => {
    server.reply({ status: 200, delayMs: Infinity });
    const impatient = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: server.url, billingTimeoutMs: 500 });
    await expect(impatient.billing.balance()).rejects.toThrow(APITimeoutError);
  });

  it('is not changed by the fetch timeoutMs', async () => {
    server.reply({ status: 200, delayMs: Infinity });
    const both = new DoubleCrawl({ billingKey: KEY, billingBaseUrl: server.url, timeoutMs: 600_000, billingTimeoutMs: 500 });
    const started = Date.now();
    await expect(both.billing.balance()).rejects.toThrow(APITimeoutError);
    expect(Date.now() - started).toBeLessThan(5000);
  });

  it('must be positive, checked by the constructor', () => {
    expect(() => new DoubleCrawl({ billingKey: KEY, billingTimeoutMs: 0 })).toThrow(ConfigurationError);
    expect(() => new DoubleCrawl({ billingKey: KEY, billingTimeoutMs: 0 })).toThrow(/^billingTimeoutMs /);
  });
});
