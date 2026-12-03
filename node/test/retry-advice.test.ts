import { describe, expect, it } from 'vitest';
import { APIConnectionError, APITimeoutError, APIUnavailableError } from '../src/errors.js';
import { readAnswer, retryable } from '../src/fetch.js';
import { withKind } from '../src/http.js';
import { Route } from '../src/route.js';
import { hasContract, readContract } from './support/contract.js';

interface Row {
  name: string;
  input: {
    transport?: { kind: string; status?: number };
    service?: { status: number; code: string; apiOutcome?: string; sessionState?: string; headers?: [string, string][] };
    target?: { status: number; headers: [string, string][] };
  };
  /** `null`: not double-crawl's answer, so no advice and never retried. */
  advice: { when: string; why: string } | null;
}

const { rows }: { rows: Row[] } = hasContract ? readContract('retry-advice.json') : { rows: [] };

const noNode = 'no router node usable';

/** Rows this SDK cannot express or deliberately answers differently, with why. */
const allowlist: Record<string, string> = {
  [noNode]: 'differs from contract: nothing was written, retried at once',
  'a refusal on the pin, session continued': "differs from client: a target's answer is returned as a page, never retried",
  'a relayed 429 on the pin, session continued': "differs from client: a target's answer is returned as a page, never retried",
  'a confined request error, relayed as a refusal on the pin':
    "differs from client: a target's answer is returned as a page, never retried",
  'a refusal on the pin with a time: now carries none':
    "differs from client: a target's answer is returned as a page, never retried",
};

const refused = () => new APIConnectionError('x', { cause: Object.assign(new Error('x'), { code: 'ECONNREFUSED' }) });

/** What a row's answer reaches the retry rule as; `null` when the SDK returns it as a page. */
async function failure({ transport, service, target }: Row['input']): Promise<unknown> {
  if (transport) {
    switch (transport.kind) {
      case 'connect':
        return refused();
      case 'unavailable':
        // The one node refuses; with only the 90 s floor left the call does not queue.
        return new Route({ host: 'api.test', fixed: ['192.0.2.1'] })
          .send({ deadline: Date.now() + 90_000, firstSend: true }, () => Promise.reject(withKind(refused(), 'connect')))
          .then(
            () => null,
            (err: unknown) => err,
          );
      case 'reset':
        return new APIConnectionError('x', { cause: Object.assign(new Error('x'), { code: 'ECONNRESET' }) });
      case 'timeout':
        return new APITimeoutError('x');
      case 'aborted':
        return new DOMException('aborted', 'AbortError');
      case 'not-api':
        return attempt({ status: transport.status!, headers: [], body: Buffer.alloc(0) });
    }
    throw new Error(`no adapter for transport ${transport.kind}`);
  }
  if (service) {
    const headers: [string, string][] = [['X-DD-Answered-By', 'double-router'], ...(service.headers ?? [])];
    if (service.sessionState) headers.push(['X-DD-Session-State', service.sessionState]);
    if (service.apiOutcome) headers.push(['X-DD-Api-Outcome', service.apiOutcome]);
    return attempt({ status: service.status, headers, body: Buffer.from(JSON.stringify({ code: service.code })) });
  }
  return attempt({ status: target!.status, headers: target!.headers, body: Buffer.alloc(0) });
}

function attempt(wire: Parameters<typeof readAnswer>[0]): unknown {
  try {
    readAnswer(wire, 'rid');
    return null;
  } catch (err) {
    return err;
  }
}

describe.skipIf(!hasContract)('contract/retry-advice.json', () => {
  it('every row: auto-retried on GET only when now and not a rotation, on POST only when not reached or untried room', async () => {
    const names = new Set(rows.map((r) => r.name));
    expect(Object.keys(allowlist).filter((n) => !names.has(n))).toEqual([]);
    const mismatches: string[] = [];
    for (const row of rows) {
      if (row.name in allowlist) continue;
      const err = await failure(row.input);
      const get = err !== null && retryable(err, 'GET');
      const post = err !== null && retryable(err, 'POST');
      const notReached = row.input.transport?.kind === 'connect';
      const wantGet = (row.advice?.when === 'now' && row.advice.why !== 'session_rotated') || notReached;
      const wantPost = notReached || row.advice?.why === 'untried_room';
      if (get !== wantGet) mismatches.push(`${row.name}: GET retried ${get}, want ${wantGet}`);
      if (post !== wantPost) mismatches.push(`${row.name}: POST retried ${post}, want ${wantPost}`);
    }
    expect(rows.length).toBeGreaterThan(0);
    expect(mismatches).toEqual([]);
  });

  it(`${noNode}: still advised later, retried at once on GET and POST`, async () => {
    const row = rows.find((r) => r.name === noNode);
    expect(row?.input).toEqual({ transport: { kind: 'unavailable' } });
    expect(row?.advice).toEqual({ when: 'later', why: 'unavailable' });
    const err = await failure(row!.input);
    expect(err).toBeInstanceOf(APIUnavailableError);
    expect(retryable(err, 'GET')).toBe(true);
    expect(retryable(err, 'POST')).toBe(true);
  });
});
