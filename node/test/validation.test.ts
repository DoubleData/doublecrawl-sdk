import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { ConfigurationError, DoubleCrawl, ValidationError, type ClientOptions, type FetchOptions } from '../src/index.js';
import { startFakeServer, targetReply, type FakeServer } from './support/fake-server.js';

let server: FakeServer;
let client: DoubleCrawl;

beforeAll(async () => {
  server = await startFakeServer();
  server.reply(targetReply('ok'));
  client = new DoubleCrawl({ apiKey: 'ddr_test_key', baseUrl: server.url });
});
afterAll(() => server.close());

async function rejects(url: string, options: FetchOptions = {}) {
  await expect(client.fetch(url, options)).rejects.toThrow(ValidationError);
  expect(server.received).toHaveLength(0);
}

describe('validation rejects', () => {
  it('url', async () => {
    await rejects('ftp://example.com/');
    await rejects('example.com/path');
    await rejects('https://');
    await rejects('not a url');
    await rejects('https://:80/');
    await rejects('https://user@:443/x');
    await rejects('https://user@/x');
    await rejects('https://user:pw@:80/');
  });

  it('url with ascii whitespace or a control character', async () => {
    for (const bad of [' ', '\t', '\n', '\r', '\0', '\x1f', '\x7f']) {
      await rejects(`https://example.com/a${bad}b`);
      await rejects(`https://exa${bad}mple.com/`);
    }
    await rejects(' https://example.com/');
    await rejects('https://example.com/\n');
  });

  it('url port', async () => {
    for (const port of [':abc', ':0', ':70000', ':+80', ':123456', ':8a']) {
      await rejects(`https://example.com${port}/`);
    }
    await rejects('https://[::1]:99999/');
    await rejects('https://[]/');
    await rejects('https://[]:443/');
  });

  it('url with a unicode space, an empty port or a port in range passes', async () => {
    const urls = [
      'https://example.com/a\u00a0b',
      'https://example.com/\u2028',
      'https://e.com:/',
      'https://e.com:1/',
      'https://e.com:65535/',
      'https://e.com:00080/',
      'https://[::1]:443/',
      'https://user:pw@e.com:8080/',
    ];
    for (const url of urls) {
      await client.fetch(url);
      expect(JSON.parse(server.received.at(-1)!.body.toString('utf8')).url).toBe(url);
      server.reply(targetReply('ok'));
    }
  });

  it('url checks never judge the path, query or fragment', async () => {
    for (const url of ['https://example.com/%zz', 'https://example.com/50%-off#a%', 'HTTPS://[::1]:8443/ä?q=%']) {
      await client.fetch(url);
      expect(JSON.parse(server.received.at(-1)!.body.toString('utf8')).url).toBe(url);
      server.reply(targetReply('ok'));
    }
  });

  it('header name', async () => {
    await rejects('https://example.com/', { headers: { 'Bad Header': 'x' } });
    await rejects('https://example.com/', { headers: [['X-Ok', 'a'], ['Bad:Name', 'b']] });
    await rejects('https://example.com/', { headers: { '': 'x' } });
  });

  it('header value', async () => {
    await rejects('https://example.com/', { headers: { 'X-Count': 1 } as never });
    await rejects('https://example.com/', { headers: { Accept: ['a', 2] } as never });
    await rejects('https://example.com/', { headers: [['X-Ok', null]] as never });
    await rejects('https://example.com/', { headers: 'Accept: a' as never });
  });

  it('body', async () => {
    await rejects('https://example.com/', { body: { a: 1 } as never });
    await rejects('https://example.com/', { body: 42 as never });
  });

  it('session id', async () => {
    await rejects('https://example.com/', { sessionId: 'has spaces' });
    await rejects('https://example.com/', { sessionId: '' });
    await rejects('https://example.com/', { sessionId: 'a'.repeat(129) });
  });

  it('request id', async () => {
    await rejects('https://example.com/', { requestId: 'has/slash' });
    await rejects('https://example.com/', { requestId: '' });
    await rejects('https://example.com/', { requestId: 'a'.repeat(129) });
  });

  it('country', async () => {
    await rejects('https://example.com/', { country: 'DEU' });
    await rejects('https://example.com/', { country: 'd1' });
  });

  it('redirect', async () => {
    await rejects('https://example.com/', { redirect: 'error' as 'manual' });
  });

  it('format and content', async () => {
    await rejects('https://example.com/', { format: 'pdf' as 'raw' });
    await rejects('https://example.com/', { format: 'markdown', content: 'some' as 'main' });
    await rejects('https://example.com/', { content: 'main' });
    await rejects('https://example.com/', { format: 'raw', content: 'main' });
  });

  it('timeout', async () => {
    await expect(client.fetch('https://example.com/', { timeoutMs: 10_000 })).rejects.toThrow(/85 s/);
    await rejects('https://example.com/', { timeoutMs: 89_999 });
    await rejects('https://example.com/', { timeoutMs: 2_147_483_648 });
    await rejects('https://example.com/', { timeoutMs: Infinity });
    await rejects('https://example.com/', { timeoutMs: NaN });
  });

  it('not a timeoutMs of exactly 90000', async () => {
    server.reply(targetReply('ok'));
    await client.fetch('https://example.com/', { timeoutMs: 90_000 });
    expect(server.received).toHaveLength(1);
    server.reply(targetReply('ok'));
  });
});

describe('client options are checked by the constructor', () => {
  const invalid: [string, ClientOptions][] = [
    ['timeoutMs under 90000', { timeoutMs: 89_999 }],
    ['timeoutMs past the timer limit', { timeoutMs: 2_147_483_648 }],
    ['timeoutMs not a number', { timeoutMs: '95000' as never }],
    ['timeoutMs NaN', { timeoutMs: NaN }],
    ['timeoutMs Infinity', { timeoutMs: Infinity }],
    ['billingTimeoutMs Infinity', { billingTimeoutMs: Infinity }],
    ['billingTimeoutMs of 0', { billingTimeoutMs: 0 }],
    ['negative billingTimeoutMs', { billingTimeoutMs: -1 }],
    ['billingTimeoutMs NaN', { billingTimeoutMs: NaN }],
    ['billingTimeoutMs not a number', { billingTimeoutMs: '500' as never }],
    ['negative maxRetries', { maxRetries: -1 }],
    ['fractional maxRetries', { maxRetries: 1.5 }],
    ['maxRetries not a number', { maxRetries: '1' as never }],
    ['baseUrl with a space', { baseUrl: 'https://api.example .com' }],
    ['baseUrl with a control character', { baseUrl: 'https://api.example.com/\x7f' }],
    ['baseUrl with a bad port', { baseUrl: 'https://api.example.com:0' }],
    ['baseUrl with a query', { baseUrl: 'https://api.example.com/?region=eu' }],
    ['baseUrl with a fragment', { baseUrl: 'https://api.example.com/#top' }],
    ['billingBaseUrl with a newline', { billingBaseUrl: 'https://app.example.com/api/v1\n' }],
    ['billingBaseUrl with a port past 65535', { billingBaseUrl: 'https://app.example.com:70000/api/v1' }],
    ['billingBaseUrl with an empty query', { billingBaseUrl: 'https://app.example.com/api/v1?' }],
  ];
  it.each(invalid)('%s', (_name, options) => {
    expect(() => new DoubleCrawl({ apiKey: 'ddr_test_key', ...options })).toThrow(ConfigurationError);
  });

  it('a timeoutMs too short names the service budget', () => {
    expect(() => new DoubleCrawl({ timeoutMs: 10_000 })).toThrow(/85 s/);
  });

  it('base urls use the same lenient check', () => {
    expect(() => new DoubleCrawl({ baseUrl: 'https://:80/' })).toThrow(ConfigurationError);
    expect(() => new DoubleCrawl({ billingBaseUrl: 'https://:80/' })).toThrow(ConfigurationError);
    expect(() => new DoubleCrawl({ baseUrl: 'https://api.example.com/50%-off', billingBaseUrl: 'http://x/%zz' })).not.toThrow();
  });

  it('a key option that is not a string is a configuration error that does not show it', () => {
    for (const [name, value] of [['apiKey', 12345], ['billingKey', { secret: 'xyz' }]] as const) {
      const err = (() => {
        try {
          new DoubleCrawl({ [name]: value as never });
        } catch (e) {
          return e;
        }
      })();
      expect(err).toBeInstanceOf(ConfigurationError);
      expect(String(err)).toBe(`ConfigurationError: ${name} must be a string`);
    }
  });

  it('valid options are accepted', () => {
    expect(() => new DoubleCrawl({ timeoutMs: 90_000, billingTimeoutMs: 1, maxRetries: 0 })).not.toThrow();
  });
});
