<div align="center">

# DoubleCrawl for Node.js

[![npm](https://img.shields.io/npm/v/@doublecrawl/sdk?color=2f6feb)](https://www.npmjs.com/package/@doublecrawl/sdk)
[![Node.js](https://img.shields.io/node/v/@doublecrawl/sdk?color=555)](https://www.npmjs.com/package/@doublecrawl/sdk)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
npm install @doublecrawl/sdk
```

```js
import { DoubleCrawl } from '@doublecrawl/sdk';

const client = new DoubleCrawl(); // reads DOUBLECRAWL_API_KEY
const page = await client.fetch('https://example.com/');
console.log(page.status, page.outcome, page.text().slice(0, 80));
```

The official Node.js SDK for DoubleCrawl, the API that fetches web pages for you: typed, ESM and CommonJS, no
runtime dependencies.

---

## Contents

- [Install](#install)
- [Quickstart](#quickstart)
- [Configuration](#configuration)
- [Fetching pages](#fetching-pages)
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts and cancellation](#timeouts-and-cancellation)
- [Sessions](#sessions)
- [Connections](#connections)
- [Billing](#billing)
- [Development](#development)

## Install

```sh
npm install @doublecrawl/sdk
```

Needs Node.js 18.14 or newer (the first 18.x with `Headers#getSetCookie`, which `page.headers` relies on). The
package ships ES modules and CommonJS with TypeScript types:

```js
import { DoubleCrawl } from '@doublecrawl/sdk';        // ESM
const { DoubleCrawl } = require('@doublecrawl/sdk');   // CommonJS
```

The typings use Node's global `Headers`, so TypeScript projects need `@types/node` (most already have it).

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```js
import { DoubleCrawl } from '@doublecrawl/sdk';

const client = new DoubleCrawl();

// Fetch a page. The promise resolves with the target's answer whatever its status.
const page = await client.fetch('https://example.com/');
console.log(page.status, page.outcome, page.requestId); // 200 delivered 3f1c…
console.log(page.text().slice(0, 80));

// Send a POST with headers and a body.
const echo = await client.fetch('https://httpbin.org/anything', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ hello: 'world' }),
});
console.log(echo.json().json); // { hello: 'world' }

// See your credits.
const balance = await client.billing.balance();
console.log(`${balance.total} credits left`);
```

## Configuration

`new DoubleCrawl(options)` takes these options. Everything is optional.

| Option | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `apiKey` | `DOUBLECRAWL_API_KEY` | | Key for `fetch` |
| `billingKey` | `DOUBLECRAWL_BILLING_KEY` | | Key for `billing.*` |
| `baseUrl` | | `https://api.doublecrawl.com` | Endpoint `fetch` sends requests to |
| `billingBaseUrl` | | `https://app.doublecrawl.com/api/v1` | Endpoint of the Billing API |
| `timeoutMs` | | `95000` | Timeout of a whole `fetch` call, retries included; from `90000` to `2147483647` |
| `billingTimeoutMs` | | `30000` | Timeout of a whole billing call, retries included; greater than `0`, at most `2147483647` |
| `maxRetries` | | `1` | How many times a failed call may be retried |
| `nodes` | | | `[]` sends every `fetch` by hostname. See [Connections](#connections) |

An option wins over its environment variable. A key option must be a string or `null` (not set); keys are trimmed
of surrounding whitespace, and a blank key counts as not set. The constructor checks the other options and throws
`ConfigurationError` for an invalid one: a base URL must be an absolute `http://` or `https://` URL with a host, a
port from 1 to 65535 if it has one, no query or fragment, and no whitespace or control characters; the timeouts
must be finite numbers; `nodes` must be a list of IPv4 addresses such as `'192.0.2.1'`. A missing key is not an error when you construct the client: the first call that needs it
rejects with `ConfigurationError`, so a fetch-only program needs no billing key. That call also rejects with
`ConfigurationError` when the key holds a control character; the message never shows the key.

## Fetching pages

```js
const page = await client.fetch(url, options);
```

`url` must be an absolute `http://` or `https://` URL with a host, a port from 1 to 65535 if it has one, and no
ASCII whitespace or control characters (Unicode spaces such as U+00A0 are fine). Beyond that only the scheme and
authority are checked; the path, query and fragment are sent exactly as you wrote them. The options:

| Option | Type | Default | Purpose |
| --- | --- | --- | --- |
| `method` | `string` | `'GET'` | HTTP method for the target, sent upper-cased |
| `headers` | object, `Headers`, `Map` or `[name, value][]` | none | Headers for the target. In an object, an array value sends the header once per item. Their order is sent too (a `Headers` sorts its names); only the first 64 names are sent as the order (the service's limit), and the service places the rest after them |
| `body` | `string \| ArrayBuffer \| ArrayBufferView` | none | Body for the target; a string is sent as UTF-8 |
| `country` | `string` | none | Two-letter country code to fetch from, such as `'DE'` (see below) |
| `sessionId` | `string` | none | Send calls from one exit address, see [Sessions](#sessions) |
| `redirect` | `'follow' \| 'manual'` | `'follow'` | `'manual'` returns a redirect as the page instead of following it |
| `format` | `'raw' \| 'markdown'` | `'raw'` | `'markdown'` turns an HTML page into Markdown, see [Markdown](#markdown) |
| `content` | `'full' \| 'main'` | `'full'` | `'main'` keeps only the page's main content; needs `format: 'markdown'` |
| `requestId` | `string` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `timeoutMs` | `number` | client's | Timeout of this call, from `90000` to `2147483647` |
| `signal` | `AbortSignal` | none | Cancels the call |

```js
// A header with two values, in order
await client.fetch('https://httpbin.org/headers', {
  headers: { Accept: ['text/html', 'application/json'] },
});

// The same, as name/value pairs
await client.fetch('https://httpbin.org/headers', {
  headers: [['Accept', 'text/html'], ['Accept', 'application/json']],
});
```

**Country.** `country` is sent with the request (lower-cased) and takes effect when the service honours it.
Check the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header, so pages normally arrive uncompressed. If you
set one and the target answers with `gzip` or `deflate`, the body is decoded for you and `Content-Encoding` and
`Content-Length` are removed from `page.headers`. Other encodings (`br`, `zstd`), bodies that fail to decode,
and bodies that would decode to more than 16 MiB are left as sent and keep their `Content-Encoding`.

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode, format,
content or timeout rejects with `ValidationError` and nothing is sent. So does `content: 'main'` without
`format: 'markdown'`.

### Markdown

Set `format: 'markdown'` to get an HTML page as Markdown. It costs the same as a raw fetch. Asking for it never
fails the request: what is not HTML (JSON, a PDF, an image) or cannot be converted comes back as the website sent
it. Check `page.format` before reading the body as Markdown.

```js
const page = await client.fetch('https://example.com/', { format: 'markdown', content: 'main' });
if (page.format === 'markdown') {
  console.log(page.text());
} else {
  console.log('kept as sent:', page.formatReason); // such as not_html
}
```

The Markdown starts with front matter (title, description, image) and ends with the page's JSON-LD in one
` ```json ` block, which can hold several JSON values one after another. `content: 'main'` leaves out what the
page marks up as menu, header, footer and asides. If that cut something you need, such as a next-page link, fetch
again with `content: 'full'`: a new, billed request. With `main`, `page.headers` holds `X-DD-Format-Content`
(`main` when something was cut, `full` when nothing was) and `X-DD-Format-Full-Bytes` (the size of the full
page's Markdown). Data in attributes and scripts is not in the Markdown: use `raw` for that. The Markdown is the
website's content: treat it as untrusted.

## The `Page`

`fetch` resolves with a `Page` for every answer from the target, a 404 or a 500 included. The target's status
and the service's verdict are separate:

| Field | Type | Meaning |
| --- | --- | --- |
| `status` | `number` | HTTP status the target answered with |
| `headers` | `Headers` | The target's headers plus the service's `X-DD-*` headers; `headers.getSetCookie()` keeps cookies apart |
| `body` | `Uint8Array` | The exact bytes of the body |
| `text()` | `string` | The body as UTF-8; invalid bytes become `U+FFFD` instead of throwing |
| `json<T>()` | `T` | The body parsed as JSON |
| `outcome` | `string` | `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `requestId` | `string` | Id of the call, to look it up in the console |
| `finalUrl` | `string \| null` | URL the page came from after redirects, when reported |
| `redirects` | `number \| null` | How many redirects were followed, when reported |
| `sessionId` | `string \| null` | The session the call used |
| `sessionState` | `string \| null` | `new`, `continued` or `rotated` |
| `format` | `string \| null` | `markdown` when the body was converted, `raw` when it is as the website sent it; `null` unless `format: 'markdown'` was asked for |
| `formatReason` | `string \| null` | Why the body stayed `raw`, such as `not_html`, `status`, `empty` or `too_large`; new values may appear |
| `retryAfterMs` | `number \| null` | How long the service advises waiting before asking again |
| `raiseForOutcome()` | `Page` | Returns the page when `delivered`; throws `AbsentError` or `RefusedError` otherwise |

```js
import { AbsentError, DoubleCrawl } from '@doublecrawl/sdk';

const client = new DoubleCrawl();
try {
  const page = (await client.fetch('https://example.com/doublecrawl-sdk-missing')).raiseForOutcome();
  console.log(page.text());
} catch (err) {
  if (!(err instanceof AbsentError)) throw err;
  console.log('no such page:', err.page.status); // no such page: 404
}
```

## Errors

Every error the SDK throws extends `DoubleCrawlError`, and every class sets `name`. The two exceptions: an
aborted call rejects with the signal's reason, and `page.json()` throws `SyntaxError` on a body that is not JSON.

If your app loads the package both through `import` and through `require`, each copy has its own error classes
and `instanceof` fails across them; compare `err.name` instead (a 403 `target_blocked` has name `'TargetBlockedError'`, a subclass of `PermissionDeniedError`).

| Class | When | What to do |
| --- | --- | --- |
| `ValidationError` | An argument of a call (URL, headers, body, ids, country, redirect, format, content, a per-call `timeoutMs`) was rejected; nothing was sent | Fix the argument the message names |
| `ConfigurationError` | A client option is invalid (`timeoutMs`, `billingTimeoutMs`, `maxRetries`, `baseUrl`, `billingBaseUrl`, `nodes`; thrown by the constructor), or a key is missing or holds a control character when a call needs it | Fix the option, or set the key the message names |
| `APIConnectionError` | The service could not be reached, something other than the service answered, or a billing answer had an unexpected shape (`status` is set for the last two) | Check connectivity to `api.doublecrawl.com`, retry later |
| `APITimeoutError` | The call's timeout passed (extends `APIConnectionError`) | Retry later; the request may have finished, so check the console's request logs first |
| `APIUnavailableError` | No API server could be reached; `cause` is the last connection error, if any (extends `APIConnectionError`) | Check connectivity to `api.doublecrawl.com`, retry later |
| `AbsentError`, `RefusedError` | Thrown by `page.raiseForOutcome()`; `err.page` is the page | The target's answer: the page is on the error |
| `APIError` | The service answered with an error. Base of the classes below | Read the code and message; report the request id if it persists |
| `BadRequestError` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out | Fix the request; the message says what is wrong |
| `AuthenticationError` | 401: the key is unknown or revoked | Check the key, or create one at https://app.doublecrawl.com/keys |
| `InsufficientCreditsError` | 402 `credits_exhausted`: no credits left | Top up at https://app.doublecrawl.com |
| `LimitReachedError` | Any other 402: the key's or agent's monthly credit limit is reached | Raise the key's or agent's monthly limit in the console, or wait for next month |
| `PermissionDeniedError` | Any other 403: the key may not do this, or the workspace is suspended | Use a key that may do this |
| `TargetBlockedError` | 403 `target_blocked`, from older routers (newer routers pace these domains, see 429 `target_rate_limited`): the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. If the URL redirected to a restricted domain, the fetch is billed and its content withheld. Extends `PermissionDeniedError` | Don't retry: fetch another site |
| `RateLimitError` | 429 `concurrency_limit_reached`: too many requests at once for the workspace or the key. 429 `target_rate_limited`: the target's domain is paced (government sites, 2 requests per second per domain across all DoubleCrawl users) and no slot came free in time; not fetched, not billed | `concurrency_limit_reached`: wait `retryAfterMs` (1 s) or send fewer at once. `target_rate_limited`: retry after `retryAfterMs` (the domain is paced for every DoubleCrawl user, so sending fewer does not help). Fetch never retries either |
| `TargetUnreachedError` | 502 `target_unreached`: the target could not be reached | Wait `retryAfterMs`, then try again |
| `ServerError` | Any other 5xx | Retry later; report the request id if it persists |

An `APIError` carries `status`, `code` (a stable machine-readable string, `'unknown'` when none was sent),
`message`, `requestId` and `retryAfterMs`. A `Retry-After` or `X-DD-Retry-After-Ms` header that is not a plain
whole number (negative, signed, fractional, or too large to hold exactly) is ignored, and the other header still
applies; `retryAfterMs` is `null` when neither gives a usable wait. Its `message` ends with the status, code and
request id, such as `no credits left (status 402, code credits_exhausted, request id 3f1c…)`. Error messages
never contain your keys.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with `TargetUnreachedError`
(`502 target_unreached`): there is no page. A returned page whose `outcome` is anything other than `delivered` or
`absent` (`refused`, `request_error`, `unreached` or a newer value) makes `raiseForOutcome()` fail with
`RefusedError`.

```js
import { APIError, DoubleCrawl, InsufficientCreditsError } from '@doublecrawl/sdk';

const client = new DoubleCrawl();
try {
  await client.fetch('https://example.com/');
} catch (err) {
  if (err instanceof InsufficientCreditsError) {
    console.log('top up at https://app.doublecrawl.com');
  } else if (err instanceof APIError) {
    console.log(err.status, err.code, err.requestId, err.retryAfterMs);
  } else {
    throw err;
  }
}
```

## Retries

The SDK retries a failed call at most `maxRetries` times (default `1`), only in the cases below.

**`fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection, for any method;
- no reachable API server (`APIUnavailableError`), as its last connection error would be, and for any method
  when none was tried;
- a connection that broke off or gave no answer, a 5xx from something other than the service, or a `500`
  from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target.

A rejected certificate is never retried, also when it made every API server unusable and the call rejects
with `APIUnavailableError` with it as `cause`. A retry carries the request id with `.r1`, `.r2`… appended.
Everything else is returned or thrown as is, with `retryAfterMs` set when the service advises a wait, so you
decide when to ask again.

**Billing calls** retry `429` and `503`, waiting the `Retry-After` the service sends (at most 30 seconds), or,
when it sends none that is usable, 1 s, 2 s, 4 s and so on, never more than 30 s per wait. When the wait would
run past the call's timeout, the call does not wait: it throws the `RateLimitError` or `ServerError` with its
`retryAfterMs`.

Set `maxRetries: 0` to turn retries off.

## Timeouts and cancellation

`fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`timeoutMs`** (default 95 seconds) is for `fetch`, at least 90 seconds. Set it on the client or per call.
- **`billingTimeoutMs`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of milliseconds. `timeoutMs` never changes it.

Both are capped at 2147483647 ms, the longest a Node.js timer can wait.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds.

A call that runs out of time rejects with `APITimeoutError`. To stop waiting sooner, pass an `AbortSignal` as
`signal`; the call then rejects with the signal's reason. A request the service already started is still
charged. With `AbortSignal.timeout()` that reason is a
`DOMException` named `TimeoutError`, not an `APITimeoutError`.

```js
const page = await client.fetch('https://example.com/', {
  timeoutMs: 180_000,
  signal: AbortSignal.timeout(170_000),
});
```

## Sessions

Calls with the same `sessionId` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```js
const first = await client.fetch('https://example.com/', { sessionId: 'checkout-42' });
const second = await client.fetch('https://example.com/', { sessionId: 'checkout-42' });
console.log(first.sessionState, second.sessionState); // new continued
```

`sessionState` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Connections

`fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a call
needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error). Create one
client and reuse it: it remembers which servers answer and keeps its connections open for the next call.

Pass `nodes: []` to send every call by hostname, for a proxy or a custom TLS setup: TLS options set on
`https.globalAgent` (such as `ca`) apply only then. Calls also go by hostname when Node.js sends them through a
proxy (`NODE_USE_ENV_PROXY=1` or `--use-env-proxy` with `HTTPS_PROXY` set) or when `https.globalAgent` was
replaced by another agent. Billing calls always go by hostname.

```js
const plain = new DoubleCrawl({ nodes: [] });
```

When no server can be reached, `fetch` rejects with `APIUnavailableError`; its `cause` is the last connection
error.

## Billing

`client.billing` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Credits are plain `number`s (the SDK throws
`DoubleCrawlError` rather than round a value past `Number.MAX_SAFE_INTEGER`), timestamps are `Date`s, and days
are `'YYYY-MM-DD'` strings in UTC.

| Method | Returns |
| --- | --- |
| `balance()` | `Balance`: `total` and `lots`, each `{ id, source, amount, remaining, expiresAt, createdAt }` |
| `usage({ from, to, byDay })` | `Usage`: `from`, `to`, `by`, `items` (`{ keyId, agentId, name, day, requests, credits }`) and `totals` |
| `invoices({ cursor })` | `InvoicePage`: `items` (`{ id, date, number, description, amountCents, status, pdfUrl, hostedUrl }`) and `nextCursor` |
| `keys()` | `Key[]`: `{ id, name, owner, status, createdAt, lastUsedAt }`; the key itself is never returned |
| `agents()` | `Agent[]`: `{ id, name, client, owner, status, createdAt, lastUsedAt }` |

`usage` reports one item per key or agent, or per key or agent and day with `byDay: true`. `from` and `to` take
a `Date` (its UTC day is used) or a `'YYYY-MM-DD'` string; `from` is inclusive and **`to` is exclusive**. Without
them the service reports the last 30 days, today included.

```js
// Credits spent per day in November 2026
const usage = await client.billing.usage({ from: '2026-11-01', to: '2026-12-01', byDay: true });
for (const item of usage.items) console.log(item.day, item.name, item.credits);
console.log('total', usage.totals.credits);

// Every invoice, page by page
let cursor;
do {
  const page = await client.billing.invoices({ cursor });
  for (const invoice of page.items) console.log(invoice.date.toISOString(), invoice.amountCents, invoice.status);
  cursor = page.nextCursor;
} while (cursor);
```

Billing errors map to the same classes as above (a bad billing key is an `AuthenticationError`); they carry no
request id.

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
