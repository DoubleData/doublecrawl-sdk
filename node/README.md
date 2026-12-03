<div align="center">

# DoubleCrawl for Node.js

[![npm](https://img.shields.io/npm/v/doublecrawl?color=2f6feb)](https://www.npmjs.com/package/doublecrawl)
[![Node.js](https://img.shields.io/node/v/doublecrawl?color=555)](https://www.npmjs.com/package/doublecrawl)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
npm install doublecrawl
```

```js
import { DoubleCrawl } from 'doublecrawl';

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
- [Router nodes](#router-nodes)
- [Billing](#billing)
- [Development](#development)

## Install

```sh
npm install doublecrawl
```

Needs Node.js 18.14 or newer (the first 18.x with `Headers#getSetCookie`, which `page.headers` relies on). The
package ships ES modules and CommonJS with TypeScript types:

```js
import { DoubleCrawl } from 'doublecrawl';        // ESM
const { DoubleCrawl } = require('doublecrawl');   // CommonJS
```

The typings use Node's global `Headers`, so TypeScript projects need `@types/node` (most already have it).

You need two keys from the [console](https://app.doublecrawl.com): an **API key** (`ddr_…`) to fetch pages and,
if you read credits, usage or invoices from code, a **Billing API key** (`dcb_…`), called the billing key below.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```js
import { DoubleCrawl } from 'doublecrawl';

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
| `nodes` | | | IPv4 addresses of the router nodes `fetch` uses instead of finding them; `[]` sends by hostname. See [Router nodes](#router-nodes) |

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

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode or timeout
rejects with `ValidationError` and nothing is sent.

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
| `retryAfterMs` | `number \| null` | How long the service advises waiting before asking again |
| `raiseForOutcome()` | `Page` | Returns the page when `delivered`; throws `AbsentError` or `RefusedError` otherwise |

```js
import { AbsentError, DoubleCrawl } from 'doublecrawl';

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
and `instanceof` fails across them; compare `err.name` instead.

| Class | When |
| --- | --- |
| `ValidationError` | An argument of a call (URL, headers, body, ids, country, redirect, a per-call `timeoutMs`) was rejected; nothing was sent |
| `ConfigurationError` | A client option is invalid (`timeoutMs`, `billingTimeoutMs`, `maxRetries`, `baseUrl`, `billingBaseUrl`, `nodes`; thrown by the constructor), or a key is missing or holds a control character when a call needs it |
| `APIConnectionError` | The service could not be reached, something other than the service answered, or a billing answer had an unexpected shape (`status` is set for the last two) |
| `APITimeoutError` | The call's timeout passed (extends `APIConnectionError`) |
| `APIUnavailableError` | No router node was usable; `cause` is the last node's error, if any (extends `APIConnectionError`) |
| `AbsentError`, `RefusedError` | Thrown by `page.raiseForOutcome()`; `err.page` is the page |
| `APIError` | The service answered with an error. Base of the classes below |
| `BadRequestError` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried |
| `AuthenticationError` | 401: the key is unknown or revoked |
| `InsufficientCreditsError` | 402 `credits_exhausted`: no credits left |
| `LimitReachedError` | Any other 402: the key's or agent's monthly credit limit is reached |
| `PermissionDeniedError` | 403: the key may not do this |
| `RateLimitError` | 429: too many requests |
| `TargetUnreachedError` | 502 `target_unreached`: the target could not be reached |
| `ServerError` | Any other 5xx |

An `APIError` carries `status`, `code` (a stable machine-readable string, `'unknown'` when none was sent),
`message`, `requestId` and `retryAfterMs`. A `Retry-After` or `X-DD-Retry-After-Ms` header that is not a plain
whole number (negative, signed, fractional, or too large to hold exactly) is ignored, and the other header still
applies; `retryAfterMs` is `null` when neither gives a usable wait. Error messages never contain your keys.

```js
import { APIError, DoubleCrawl, InsufficientCreditsError } from 'doublecrawl';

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
- no usable router node (`APIUnavailableError`), as its last node's error would be, and for any method when no
  node was tried;
- a connection that broke off or gave no answer, a 5xx from something other than the service, or a `500`
  from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target.

A rejected certificate is never retried, also when it made every router node unusable and the call rejects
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

- **`timeoutMs`** (default 95 seconds) is for `fetch`. It must be at least 90 seconds, because the service may
  spend up to 85 seconds on one request. Set it on the client or per call.
- **`billingTimeoutMs`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of milliseconds. `timeoutMs` never changes it.

Both are capped at 2147483647 ms, the longest a Node.js timer can wait.

A call that runs out of time rejects with `APITimeoutError`. To cancel a fetch yourself, pass an
`AbortSignal`; the call then rejects with the signal's reason. With `AbortSignal.timeout()` that reason is a
`DOMException` named `TimeoutError`, not an `APITimeoutError`.

```js
const page = await client.fetch('https://example.com/', {
  timeoutMs: 180_000,
  signal: AbortSignal.timeout(170_000),
});
```

## Sessions

Calls with the same `sessionId` leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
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

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. `fetch` connects to them by address
itself, instead of leaving the choice to the system's resolver:

- **Finding them.** The first call reads the hostname's IPv4 addresses (A records) from DNS, waiting at most 5
  seconds; after that the SDK asks a node for the current list every 30 seconds, every 5 seconds while a node
  is left out or a call waits. A call starts the refresh and does not wait for it. An address leaves the list
  after three answers without it. While no address is known, calls go by hostname.
- **Sessions.** Calls with the same `sessionId` go to the same node while it is usable; calls without one are
  spread at random. A session also works on another node, so a move is not an error; the same node only lets the
  service reuse what it holds for the session.
- **Failures.** A node whose connection is refused, not made within 5 seconds (TLS handshake included), or
  fails the TLS handshake is left out for 5 seconds, then 10, 20 and 60 while it keeps failing, and the call
  moves on to the next node with the same request id: the first node never saw it. A connection that drops
  after the request was sent, or a call that runs out of time, is not moved to another node, because the node
  may have acted on it; it goes through the [retry rules](#retries). A move needs at least 90 seconds of the
  call's timeout left: after a connect that took the full 5 seconds, the default 95-second timeout leaves
  less, and the call rejects with `APIUnavailableError`; a `timeoutMs` of 100000 leaves room to move on.
- **No usable node.** The call waits for one, at most 10 seconds and never so long that less than 90 seconds of
  its timeout would be left (with the default 95-second timeout, about 5 seconds), then rejects with
  `APIUnavailableError`, whose `cause` is the last node's error.

The certificate is always checked against the base URL's host (its IP address when the base URL has one),
never against a node's address, and `Host` is that host. The list of nodes, their health and the waiting calls
belong to one client: create one client and reuse it. TLS options set on `https.globalAgent` (such as `ca`) do
not apply to routed calls; pass `nodes: []` to keep them.

Routing applies when `baseUrl` is `https` with a hostname (not an IP address or `localhost`). Calls go by
hostname instead when Node.js sends them through a proxy (`NODE_USE_ENV_PROXY=1` or `--use-env-proxy` with
`HTTPS_PROXY` set; hosts that `NO_PROXY` excludes too) or when `https.globalAgent` was replaced by another agent.
The `nodes` option overrides the default:

```js
// Only these nodes, never refreshed; also with an http:// baseUrl.
const pinned = new DoubleCrawl({ nodes: ['192.0.2.10', '192.0.2.11'] });
// By hostname, as without routing.
const plain = new DoubleCrawl({ nodes: [] });
```

A proxy wins over `nodes`. Billing calls always go by hostname.

## Billing

`client.billing` reads the account of the billing key. Credits are plain `number`s (the SDK throws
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
