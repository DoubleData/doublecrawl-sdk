// Live checks of the Node SDK against the production API. Reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY.
import { randomBytes } from 'node:crypto';
import { promises as dns } from 'node:dns';
import { AbsentError, AuthenticationError, DoubleCrawl, ValidationError } from '@doublecrawl/sdk';

const client = new DoubleCrawl();
const sid = `sdk-verify-node-${randomBytes(4).toString('hex')}`;

function check(condition, why) {
  if (!condition) throw new Error(why);
}

async function rejectsWith(promise, ErrorClass) {
  try {
    await promise;
  } catch (err) {
    check(err instanceof ErrorClass, `expected ${ErrorClass.name}, got ${err?.name}: ${err?.message}`);
    return err;
  }
  throw new Error(`expected ${ErrorClass.name}, got no error`);
}

const checks = [
  ['fetch example.com', async () => {
    const page = await client.fetch('https://example.com/');
    check(page.outcome === 'delivered', `outcome ${page.outcome}`);
    check(page.status === 200, `status ${page.status}`);
    check(page.text().includes('Example Domain'), 'body has no "Example Domain"');
    check(page.requestId, 'no request id');
  }],
  ['post to httpbin', async () => {
    const page = await client.fetch('https://httpbin.org/anything', {
      method: 'POST',
      headers: { 'X-Sdk-Check': 'yes', 'Content-Type': 'text/plain' },
      body: 'hello sdk',
    });
    check(page.outcome === 'delivered', `outcome ${page.outcome}`);
    const echo = page.json();
    check(echo.method === 'POST', `method ${echo.method}`);
    check(echo.data === 'hello sdk', `data ${JSON.stringify(echo.data)}`);
    check(echo.headers['X-Sdk-Check'] === 'yes', `X-Sdk-Check ${echo.headers['X-Sdk-Check']}`);
  }],
  ['missing page is absent', async () => {
    const page = await client.fetch('https://example.com/doublecrawl-sdk-missing');
    check(page.status === 404, `status ${page.status}`);
    check(page.outcome === 'absent', `outcome ${page.outcome}`);
    await rejectsWith(Promise.resolve().then(() => page.raiseForOutcome()), AbsentError);
  }],
  ['session is kept', async () => {
    const first = await client.fetch('https://example.com/', { sessionId: sid });
    const second = await client.fetch('https://example.com/', { sessionId: sid });
    check(first.sessionId === sid && second.sessionId === sid, `session ids ${first.sessionId}, ${second.sessionId}`);
    check(first.sessionState === 'new', `first session state ${first.sessionState}`);
    check(second.sessionState === 'continued', `second session state ${second.sessionState}`);
  }],
  ['country is accepted', async () => {
    const page = await client.fetch('https://example.com/', { country: 'DE' });
    check(page.outcome === 'delivered', `outcome ${page.outcome}`);
  }],
  ['connections: an unreachable API server is passed over', async () => {
    // 192.0.2.1 is a documentation address that never answers; 100 s leaves room to move on after its 5 s.
    const nodes = ['192.0.2.1', ...(await dns.resolve4('api.doublecrawl.com'))];
    for (const sessionId of [undefined, `${sid}-nodes`]) {
      const page = await new DoubleCrawl({ nodes, timeoutMs: 100_000 }).fetch('https://example.com/', { sessionId });
      check(page.outcome === 'delivered', `outcome ${page.outcome}`);
    }
  }],
  ['connections: by hostname', async () => {
    const page = await new DoubleCrawl({ nodes: [] }).fetch('https://example.com/');
    check(page.outcome === 'delivered', `outcome ${page.outcome}`);
  }],
  ['local validation', async () => {
    await rejectsWith(client.fetch('ftp://example.com/'), ValidationError);
    await rejectsWith(client.fetch('https://example.com/', { timeoutMs: 10_000 }), ValidationError);
  }],
  ['invalid api key', async () => {
    const invalid = new DoubleCrawl({ apiKey: 'ddr_invalid' });
    const err = await rejectsWith(invalid.fetch('https://example.com/'), AuthenticationError);
    check(err.requestId, 'no request id');
  }],
  ['billing', async () => {
    const balance = await client.billing.balance();
    check(balance.total >= 0, `total ${balance.total}`);
    check(balance.lots.every((lot) => lot.remaining <= lot.amount), 'a lot has more remaining than its amount');
    await client.billing.usage();
    const byDay = await client.billing.usage({ byDay: true });
    check(byDay.by === 'day', `by ${byDay.by}`);
    await client.billing.invoices();
    const keys = await client.billing.keys();
    check(keys.length >= 1, 'no keys');
    await client.billing.agents();
  }],
  ['invalid billing key', async () => {
    await rejectsWith(new DoubleCrawl({ billingKey: 'dcb_invalid' }).billing.balance(), AuthenticationError);
  }],
];

for (const [i, [name, run]] of checks.entries()) {
  try {
    await run();
    console.log(`ok ${i + 1} ${name}`);
  } catch (err) {
    console.log(`FAIL ${i + 1} ${name}: ${err?.message ?? err}`);
    process.exit(1);
  }
}
