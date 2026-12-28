import { deflateRawSync, deflateSync, gzipSync } from 'node:zlib';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import {
  AbsentError,
  APIConnectionError,
  AuthenticationError,
  ConfigurationError,
  DoubleCrawl,
  RefusedError,
} from '../src/index.js';
import { startFakeServer, targetReply, type FakeServer } from './support/fake-server.js';

const KEY = 'ddr_secret_key_value';
let server: FakeServer;
let client: DoubleCrawl;

beforeAll(async () => {
  server = await startFakeServer();
  client = new DoubleCrawl({ apiKey: KEY, baseUrl: server.url });
});
afterAll(() => server.close());
afterEach(() => vi.restoreAllMocks());

const fetchPage = () => client.fetch('https://example.com/');

describe('page', () => {
  it('text replaces invalid utf8', async () => {
    server.reply(targetReply(Buffer.from([0x63, 0x61, 0x66, 0xe9, 0x21])));
    const page = await fetchPage();
    expect(page.text()).toBe('caf�!');
  });

  it('binary body bytes exact', async () => {
    const bytes = Buffer.from(Array.from({ length: 256 }, (_, i) => i));
    server.reply(targetReply(bytes, [['Content-Type', 'image/png']]));
    const page = await fetchPage();
    expect(page.body).toBeInstanceOf(Uint8Array);
    expect(Buffer.from(page.body)).toEqual(bytes);
  });

  it('gzip decoded and headers cleaned', async () => {
    const encoded: [string, Buffer][] = [
      ['gzip', gzipSync('hello gzip')],
      ['deflate', deflateSync('hello gzip')],
      ['deflate', deflateRawSync('hello gzip')],
    ];
    for (const [encoding, body] of encoded) {
      server.reply(
        targetReply(body, [
          ['Content-Encoding', encoding],
          ['Content-Length', String(body.length)],
          ['Content-Type', 'text/plain'],
        ]),
      );
      const page = await fetchPage();
      expect(page.text()).toBe('hello gzip');
      expect(page.headers.has('content-encoding')).toBe(false);
      expect(page.headers.has('content-length')).toBe(false);
      expect(page.headers.get('content-type')).toBe('text/plain');
    }
  });

  it('keeps a body that would decode past 16 MiB as sent', async () => {
    const body = gzipSync(Buffer.alloc((16 << 20) + 1));
    server.reply(targetReply(body, [['Content-Encoding', 'gzip']]));
    const page = await fetchPage();
    expect(Buffer.from(page.body)).toEqual(body);
    expect(page.headers.get('content-encoding')).toBe('gzip');
  });

  it('exposes answer headers and fields', async () => {
    server.reply(
      targetReply('{"a":1}', [
        ['Set-Cookie', 'a=1'],
        ['Set-Cookie', 'b=2'],
        ['Retry-After', '120'],
      ]),
    );
    const page = await fetchPage();
    expect(page.status).toBe(200);
    expect(page.headers.getSetCookie()).toEqual(['a=1', 'b=2']);
    expect(page.json<{ a: number }>()).toEqual({ a: 1 });
    expect(page.retryAfterMs).toBeNull();
    expect(page.finalUrl).toBeNull();
    expect(page.redirects).toBeNull();
    expect(page.sessionId).toBeNull();
    expect(page.sessionState).toBeNull();
    expect(page.format).toBeNull();
    expect(page.formatReason).toBeNull();
  });

  it('reads the format headers', async () => {
    server.reply(targetReply('{"a":1}', [['X-DD-Format', 'raw'], ['X-DD-Format-Reason', 'not_html']]));
    const page = await fetchPage();
    expect(page.format).toBe('raw');
    expect(page.formatReason).toBe('not_html');
  });

  it('raise for outcome', async () => {
    server.reply(targetReply('ok'));
    const delivered = await fetchPage();
    expect(delivered.raiseForOutcome()).toBe(delivered);

    server.reply(targetReply('gone', [], 404));
    const absent = await fetchPage();
    expect(() => absent.raiseForOutcome()).toThrow(AbsentError);
    try {
      absent.raiseForOutcome();
    } catch (err) {
      expect((err as AbsentError).page).toBe(absent);
    }

    for (const outcome of ['refused', 'request_error', 'unreached', 'future_value']) {
      server.reply({
        status: 403,
        headers: [
          ['X-DD-Answered-By', 'target'],
          ['X-DD-Target-Outcome', outcome],
        ],
      });
      const refused = await fetchPage();
      expect(refused.outcome).toBe(outcome);
      expect(() => refused.raiseForOutcome()).toThrow(RefusedError);
      expect(() => refused.raiseForOutcome()).toThrow(outcome);
    }
  });

  it('error text has no key', async () => {
    server.reply({
      status: 401,
      headers: [
        ['X-DD-Answered-By', 'double-router'],
        ['X-DD-Request-Id', 'req-401'],
      ],
      body: '{"code":"unauthorized","error":"missing or unknown bearer token","requestId":"req-401"}',
    });
    const err = (await fetchPage().catch((e: unknown) => e)) as AuthenticationError;
    expect(err).toBeInstanceOf(AuthenticationError);
    expect(err.name).toBe('AuthenticationError');
    expect(err.message).toBe('missing or unknown bearer token (status 401, code unauthorized, request id req-401)');
    expect(err.requestId).toBe('req-401');
    for (const text of [err.message, String(err), err.stack ?? '', JSON.stringify(err)]) {
      expect(text).not.toContain(KEY);
    }
  });

  it('answer without answered-by is a connection error', async () => {
    server.reply({ status: 502, body: 'bad gateway' });
    const err = (await fetchPage().catch((e: unknown) => e)) as APIConnectionError;
    expect(err).toBeInstanceOf(APIConnectionError);
    expect(err.status).toBe(502);
  });

  it('router body that is not json gives code unknown', async () => {
    server.reply({
      status: 503,
      headers: [
        ['X-DD-Answered-By', 'double-router'],
        ['Retry-After', '4'],
      ],
      body: 'oops',
    });
    const err = (await fetchPage().catch((e: unknown) => e)) as { code: string; retryAfterMs: number; message: string };
    expect(err.code).toBe('unknown');
    expect(err.message).toBe('unknown (status 503, code unknown)');
    expect(err.retryAfterMs).toBe(4000);
  });

  it('a retry-after that is signed, fractional, negative or too large counts as absent', async () => {
    const bad = ['-1', '+4', '1.5', '4e3', '9007199254740993', '1, 2'];
    const headers: [string, string][] = [
      ...bad.flatMap((v): [string, string][] => [['Retry-After', v], ['X-DD-Retry-After-Ms', v]]),
      ['Retry-After', '9007199254741'],
    ];
    const limited = (...extra: [string, string][]) => ({
      status: 429,
      headers: [['X-DD-Answered-By', 'double-router'], ...extra] as [string, string][],
      body: '{}',
    });
    const retryAfterMs = async () =>
      ((await fetchPage().catch((e: unknown) => e)) as { retryAfterMs: number | null }).retryAfterMs;
    for (const header of headers) {
      server.reply(limited(header));
      expect(await retryAfterMs(), header.join(': ')).toBeNull();
    }
    server.reply(limited(['X-DD-Retry-After-Ms', '9007199254740991']));
    expect(await retryAfterMs()).toBe(Number.MAX_SAFE_INTEGER);
    server.reply(limited(['X-DD-Retry-After-Ms', '-1'], ['Retry-After', '4']));
    expect(await retryAfterMs()).toBe(4000);
  });
});

describe('abort', () => {
  it('rejects with the signal reason and sends nothing', async () => {
    server.reply(targetReply('ok'));
    const reason = new Error('stop');
    await expect(client.fetch('https://example.com/', { signal: AbortSignal.abort(reason) })).rejects.toBe(reason);
    expect(server.received).toHaveLength(0);
  });

  it('rejects with the signal reason while in flight and leaves no timer', async () => {
    server.reply({ status: 200, delayMs: Infinity });
    const set = vi.spyOn(globalThis, 'setTimeout');
    const clear = vi.spyOn(globalThis, 'clearTimeout');
    const controller = new AbortController();
    const pending = client.fetch('https://example.com/', { signal: controller.signal });
    await vi.waitFor(() => expect(server.received).toHaveLength(1));
    const reason = new Error('stop');
    controller.abort(reason);
    await expect(pending).rejects.toBe(reason);
    const deadlineTimers = set.mock.results.filter((_, i) => Number(set.mock.calls[i]![1]) >= 90_000);
    expect(deadlineTimers).toHaveLength(1);
    expect(clear.mock.calls.map(([timer]) => timer)).toContain(deadlineTimers[0]!.value);
  });
});

describe('connection', () => {
  it('body that breaks off mid-read is a connection error', async () => {
    const noRetry = new DoubleCrawl({ apiKey: KEY, baseUrl: server.url, maxRetries: 0 });
    server.reply({ ...targetReply('partial body'), breakOff: true });
    await expect(noRetry.fetch('https://example.com/')).rejects.toThrow(APIConnectionError);
  });

  it('rejects a base url that is not absolute http(s) at construction', () => {
    for (const baseUrl of ['not a url', 'ftp://example.com', '/relative']) {
      expect(() => new DoubleCrawl({ apiKey: KEY, baseUrl })).toThrow(ConfigurationError);
    }
  });
});
