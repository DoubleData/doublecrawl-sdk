import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { setTimeout as sleep } from 'node:timers/promises';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import {
  APIConnectionError,
  APITimeoutError,
  DoubleCrawl,
  Page,
  ServerError,
  TargetUnreachedError,
  type APIError,
} from '../src/index.js';
import { hasContract, readContract } from './support/contract.js';
import { startFakeServer, targetReply, type FakeServer, type Reply } from './support/fake-server.js';

vi.mock('node:timers/promises', async (original) => {
  const actual = await original<typeof import('node:timers/promises')>();
  return { ...actual, setTimeout: vi.fn(actual.setTimeout) };
});

interface Case {
  name: string;
  response: { status: number; headers: [string, string][]; bodyBase64: string };
  expect: { requestId: string | null; retryAfterMs?: number };
}

const { cases }: { cases: Case[] } = hasContract ? readContract('fixtures.json') : { cases: [] };
const caseReply = (c: Case): Reply => ({
  status: c.response.status,
  headers: c.response.headers,
  body: Buffer.from(c.response.bodyBase64, 'base64'),
});
const internalError: Reply = {
  status: 500,
  headers: [['X-DD-Answered-By', 'double-router']],
  body: '{"code":"internal_error","error":"internal error","requestId":"r"}',
};

let server: FakeServer;
let client: DoubleCrawl;

beforeAll(async () => {
  server = await startFakeServer();
  client = new DoubleCrawl({ apiKey: 'ddr_test_key', baseUrl: server.url });
});
afterAll(() => server.close());
afterEach(() => {
  vi.useRealTimers();
  vi.mocked(sleep).mockReset();
});

const ids = () => server.received.map((r) => r.headers['x-dd-request-id']);

describe('retry', () => {
  it('internal error on GET is retried once', async () => {
    server.reply(internalError, targetReply('ok'));
    const page = await client.fetch('https://example.com/', { requestId: 'rid-1' });
    expect(page.text()).toBe('ok');
    expect(ids()).toEqual(['rid-1', 'rid-1.r1']);
  });

  it('internal error on HEAD is retried once', async () => {
    server.reply(internalError, targetReply(''));
    await client.fetch('https://example.com/', { method: 'HEAD' });
    expect(server.received).toHaveLength(2);
  });

  it('internal error on POST is not retried', async () => {
    server.reply(internalError, targetReply('ok'));
    await expect(client.fetch('https://example.com/', { method: 'POST' })).rejects.toThrow(ServerError);
    expect(server.received).toHaveLength(1);
  });

  it.skipIf(!hasContract)('target unreached with retry now is retried for POST', async () => {
    const now = cases.find((c) => c.expect.requestId === 'contract-46')!;
    expect(now.name).toMatch(/^now:/);
    server.reply(caseReply(now), targetReply('ok'));
    const page = await client.fetch('https://example.com/', { method: 'POST', body: 'x', requestId: 'rid-2' });
    expect(page).toBeInstanceOf(Page);
    expect(ids()).toEqual(['rid-2', 'rid-2.r1']);
  });

  it('bare Retry-After 0 on target unreached is not retry now', async () => {
    server.reply(
      {
        status: 502,
        headers: [
          ['X-DD-Answered-By', 'double-router'],
          ['Retry-After', '0'],
        ],
        body: '{"code":"target_unreached","error":"target unreached","requestId":"r"}',
      },
      targetReply('ok'),
    );
    await expect(client.fetch('https://example.com/', { method: 'POST' })).rejects.toThrow(TargetUnreachedError);
    expect(server.received).toHaveLength(1);
  });

  it('a 500 under a rotated session is not retried', async () => {
    server.reply(
      { ...internalError, headers: [...internalError.headers!, ['X-DD-Session-State', 'rotated']] },
      targetReply('ok'),
    );
    await expect(client.fetch('https://example.com/', { sessionId: 's1' })).rejects.toThrow(ServerError);
    expect(server.received).toHaveLength(1);
  });

  it('a retry-now 502 under a rotated session is not retried', async () => {
    server.reply(
      {
        status: 502,
        headers: [
          ['X-DD-Answered-By', 'double-router'],
          ['X-DD-Retry-After-Ms', '0'],
          ['X-DD-Session-State', 'rotated'],
        ],
        body: '{"code":"target_unreached","error":"target unreached","requestId":"r"}',
      },
      targetReply('ok'),
    );
    await expect(client.fetch('https://example.com/', { method: 'POST' })).rejects.toThrow(TargetUnreachedError);
    expect(server.received).toHaveLength(1);
  });

  it('a 500 with any code on GET is retried once', async () => {
    server.reply({ ...internalError, body: '{"code":"something_new"}' }, targetReply('ok'));
    expect((await client.fetch('https://example.com/')).text()).toBe('ok');
    expect(server.received).toHaveLength(2);
  });

  it('retry id is cut to at most 128 characters', async () => {
    server.reply(internalError, targetReply('ok'));
    const longId = 'a'.repeat(128);
    await client.fetch('https://example.com/', { requestId: longId });
    expect(ids()).toEqual([longId, `${'a'.repeat(125)}.r1`]);
  });

  const unanswered: [string, Reply][] = [
    ['a connection that breaks off', { ...targetReply('partial'), breakOff: true }],
    ['a 502 without X-DD-Answered-By', { status: 502, body: 'bad gateway' }],
  ];
  it.each(unanswered)('%s is retried for GET only', async (_name, reply) => {
    server.reply(reply);
    await expect(client.fetch('https://example.com/', { method: 'POST' })).rejects.toThrow(APIConnectionError);
    expect(server.received).toHaveLength(1);
    server.reply(reply);
    await expect(client.fetch('https://example.com/')).rejects.toThrow(APIConnectionError);
    expect(server.received).toHaveLength(2);
  });

  const later = cases.filter((c) => c.name.startsWith('later:'));
  it.skipIf(!hasContract).each(later.map((c) => [c.name, c] as const))('%s is not retried', async (_name, c) => {
    server.reply(caseReply(c), targetReply('ok'));
    const result = await client.fetch('https://example.com/').catch((e: unknown) => e as APIError);
    expect(server.received).toHaveLength(1);
    expect((result as Page | APIError).retryAfterMs).toBe(c.expect.retryAfterMs);
  });

  it('connection refused is retried up to maxRetries', async () => {
    const closed = createServer();
    await new Promise<void>((resolve) => closed.listen(0, '127.0.0.1', resolve));
    const { port } = closed.address() as AddressInfo;
    await new Promise((resolve) => closed.close(resolve));

    const refused = new DoubleCrawl({ apiKey: 'ddr_test_key', baseUrl: `http://127.0.0.1:${port}` });
    vi.mocked(sleep).mockImplementation(() => Promise.resolve() as never);
    await expect(refused.fetch('https://example.com/', { method: 'POST' })).rejects.toThrow(APIConnectionError);
    // maxRetries 1: exactly one wait of 1 s ± 20 % between the two attempts.
    const waits = vi.mocked(sleep).mock.calls.map(([ms]) => Number(ms));
    expect(waits).toHaveLength(1);
    expect(waits[0]).toBeGreaterThanOrEqual(800);
    expect(waits[0]).toBeLessThanOrEqual(1200);
  });

  it('an abort during the wait before a retry rejects with the reason', async () => {
    server.reply(internalError, targetReply('ok'));
    const controller = new AbortController();
    const reason = new Error('stop');
    const { setTimeout: actual } = await vi.importActual<typeof import('node:timers/promises')>('node:timers/promises');
    vi.mocked(sleep).mockImplementationOnce((...args) => {
      const waiting = actual(...args);
      controller.abort(reason);
      return waiting;
    });
    await expect(client.fetch('https://example.com/', { signal: controller.signal })).rejects.toBe(reason);
    expect(server.received).toHaveLength(1);
  });

  it('a call past its timeout raises APITimeoutError', async () => {
    server.reply({ status: 200, delayMs: Infinity });
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] });
    const pending = client.fetch('https://example.com/');
    const settled = expect(pending).rejects.toThrow(APITimeoutError);
    await vi.waitFor(() => expect(server.received).toHaveLength(1));
    await vi.advanceTimersByTimeAsync(95_000);
    await settled;
  });

  it('no retry when under floor', { timeout: 15_000 }, async () => {
    server.reply({ ...internalError, delayMs: 6000 }, targetReply('ok'));
    await expect(client.fetch('https://example.com/', { timeoutMs: 95_000 })).rejects.toThrow(ServerError);
    expect(server.received).toHaveLength(1);
  });
});
