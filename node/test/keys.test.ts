import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { ConfigurationError, DoubleCrawl } from '../src/index.js';
import { startFakeServer, targetReply, type FakeServer } from './support/fake-server.js';

let server: FakeServer;

beforeAll(async () => {
  server = await startFakeServer();
});
afterAll(() => server.close());
afterEach(() => vi.unstubAllEnvs());

const fetchWith = (options: { apiKey?: string }) =>
  new DoubleCrawl({ ...options, baseUrl: server.url }).fetch('https://example.com/');
const balanceWith = (options: { billingKey?: string }) =>
  new DoubleCrawl({ ...options, billingBaseUrl: server.url }).billing.balance();
const authorization = () => server.received.at(-1)!.headers.authorization;

describe('keys', () => {
  it('surrounding whitespace is stripped', async () => {
    server.reply(targetReply('ok'));
    await fetchWith({ apiKey: ' \tddr_padded\n' });
    expect(authorization()).toBe('Bearer ddr_padded');

    vi.stubEnv('DOUBLECRAWL_API_KEY', '  ddr_env_padded  ');
    await fetchWith({});
    expect(authorization()).toBe('Bearer ddr_env_padded');

    server.reply({ status: 200, body: '{"total":1,"lots":[]}' });
    await balanceWith({ billingKey: ' dcb_padded ' });
    expect(authorization()).toBe('Bearer dcb_padded');
  });

  it('a blank key falls back to the environment', async () => {
    vi.stubEnv('DOUBLECRAWL_API_KEY', 'ddr_from_env');
    vi.stubEnv('DOUBLECRAWL_BILLING_KEY', 'dcb_from_env');
    server.reply(targetReply('ok'));
    await fetchWith({ apiKey: ' \t ' });
    expect(authorization()).toBe('Bearer ddr_from_env');

    server.reply({ status: 200, body: '{"total":1,"lots":[]}' });
    await balanceWith({ billingKey: '\n' });
    expect(authorization()).toBe('Bearer dcb_from_env');
  });

  it('a null key option falls back to the environment', async () => {
    vi.stubEnv('DOUBLECRAWL_API_KEY', 'ddr_from_env');
    vi.stubEnv('DOUBLECRAWL_BILLING_KEY', 'dcb_from_env');
    server.reply(targetReply('ok'));
    await new DoubleCrawl({ apiKey: null, baseUrl: server.url }).fetch('https://example.com/');
    expect(authorization()).toBe('Bearer ddr_from_env');

    server.reply({ status: 200, body: '{"total":1,"lots":[]}' });
    await new DoubleCrawl({ billingKey: null, billingBaseUrl: server.url }).billing.balance();
    expect(authorization()).toBe('Bearer dcb_from_env');
  });

  it('a blank key and a blank environment variable count as missing', async () => {
    vi.stubEnv('DOUBLECRAWL_API_KEY', '   ');
    vi.stubEnv('DOUBLECRAWL_BILLING_KEY', '');
    server.reply(targetReply('ok'));
    await expect(fetchWith({ apiKey: ' ' })).rejects.toThrow(ConfigurationError);
    await expect(balanceWith({ billingKey: ' ' })).rejects.toThrow(ConfigurationError);
    expect(server.received).toHaveLength(0);
  });

  it('a key with a control character is a configuration error that never shows the key', async () => {
    server.reply(targetReply('ok'));
    for (const key of ['ddr_sec\0ret', 'ddr_sec\nret', 'ddr_sec\x7fret']) {
      const fetchErr = await fetchWith({ apiKey: key }).catch((e: unknown) => e);
      expect(fetchErr).toBeInstanceOf(ConfigurationError);
      expect(String(fetchErr)).not.toContain('sec');
      const billingErr = await balanceWith({ billingKey: key.replace('ddr', 'dcb') }).catch((e: unknown) => e);
      expect(billingErr).toBeInstanceOf(ConfigurationError);
      expect(String(billingErr)).not.toContain('sec');
    }
    vi.stubEnv('DOUBLECRAWL_API_KEY', 'ddr_sec\rret');
    await expect(fetchWith({})).rejects.toThrow(ConfigurationError);
    expect(server.received).toHaveLength(0);
  });
});
