<div align="center">

# DoubleCrawl for PHP

[![Packagist](https://img.shields.io/packagist/v/doublecrawl/doublecrawl-sdk?color=2f6feb)](https://packagist.org/packages/doublecrawl/doublecrawl-sdk)
[![PHP](https://img.shields.io/packagist/dependency-v/doublecrawl/doublecrawl-sdk/php?color=555)](https://packagist.org/packages/doublecrawl/doublecrawl-sdk)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
composer require doublecrawl/doublecrawl-sdk
```

```php
<?php

require __DIR__ . '/vendor/autoload.php';

use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl(); // reads DOUBLECRAWL_API_KEY
$page = $client->fetch('https://example.com/');
echo $page->status, ' ', $page->outcome, ' ', substr($page->text(), 0, 80), "\n";
```

The official PHP SDK for DoubleCrawl, the API that fetches web pages for you: named arguments, readonly result
objects, typed exceptions, built on [Guzzle](https://docs.guzzlephp.org/).

---

## Contents

- [Install](#install)
- [Quickstart](#quickstart)
- [Configuration](#configuration)
- [Fetching pages](#fetching-pages)
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts](#timeouts)
- [Sessions](#sessions)
- [Router nodes](#router-nodes)
- [Billing](#billing)
- [Your own Guzzle client](#your-own-guzzle-client)
- [Testing your code](#testing-your-code)

## Install

```sh
composer require doublecrawl/doublecrawl-sdk
```

Needs PHP 8.1 or newer with the `json` and `zlib` extensions. It depends on `guzzlehttp/guzzle` 7.9 or newer
(and the PSR-7 interfaces it uses). With `ext-curl` installed (the usual case), Guzzle sends through curl.
The key arguments carry `#[\SensitiveParameter]`, which keeps them out of exception traces from PHP 8.2 on.

You need two keys from the [console](https://app.doublecrawl.com): an **API key** (`ddr_…`) to fetch pages and,
if you read credits, usage or invoices from code, a **Billing API key** (`dcb_…`), called the billing key below.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();

// Fetch a page. You get the target's answer whatever its status.
$page = $client->fetch('https://example.com/');
echo $page->status, ' ', $page->outcome, "\n"; // 200 delivered
echo substr($page->text(), 0, 80), "\n";

// Send a POST with headers and a body.
$echo = $client->fetch(
    'https://httpbin.org/anything',
    method: 'POST',
    headers: ['Content-Type' => 'application/json'],
    body: '{"hello": "world"}',
);
echo $echo->json()['json']['hello'], "\n"; // world

// See your credits.
$balance = $client->billing->balance();
echo "{$balance->total} credits left\n";
```

Keep one client for many calls. On PHP 8.4 and later it keeps its connections open between calls and reuses them
(see [Your own Guzzle client](#your-own-guzzle-client)); they close when the client object is freed, so there is
nothing to close. It also holds what it knows about the router nodes (see [Router nodes](#router-nodes)).

## Configuration

`new DoubleCrawl(...)` takes these named arguments. Everything is optional.

| Argument | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `apiKey` | `DOUBLECRAWL_API_KEY` | | Key for `fetch` |
| `billingKey` | `DOUBLECRAWL_BILLING_KEY` | | Key for `$client->billing` |
| `baseUrl` | | `https://api.doublecrawl.com` | Endpoint `fetch` sends requests to |
| `billingBaseUrl` | | `https://app.doublecrawl.com/api/v1` | Endpoint of the Billing API |
| `timeout` | | `95.0` | Seconds a whole `fetch` may take, retries included; at least `90` |
| `billingTimeout` | | `30.0` | Seconds a whole billing call may take, retries included; more than `0` |
| `maxRetries` | | `1` | How many times a failed call may be retried; `0` or more |
| `httpClient` | | a new `GuzzleHttp\Client` | A `GuzzleHttp\ClientInterface` to send through, see [below](#your-own-guzzle-client) |
| `nodes` | | | IPv4 addresses of the router nodes `fetch` uses instead of finding them; `[]` sends by hostname. See [Router nodes](#router-nodes) |

An argument wins over its environment variable. Environment variables are read from `$_ENV`, then `$_SERVER`,
then `getenv()`, so keys loaded by a framework's `.env` loader are found. Surrounding whitespace is stripped
from a key (a key read from a file often ends in a newline), and an empty key counts as not set. A missing key
is not an error when you build the client: the first call that needs it throws `ConfigurationException`, so a
fetch-only program needs no billing key.

The constructor throws `ConfigurationException` for an option out of range, for a key that contains a control
character (the message names the argument or variable, never the key), and for a base URL that is not an
absolute `http://` or `https://` URL with a host, has a port outside 1–65535, contains whitespace, or carries a
query or fragment. It also throws it when `nodes` holds anything but IPv4 addresses such as `'192.0.2.10'`.

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl(apiKey: getenv('MY_DOUBLECRAWL_KEY') ?: null, timeout: 180.0, maxRetries: 2);
echo $client->fetch('https://example.com/')->status, "\n"; // 200
```

## Fetching pages

```text
$client->fetch(string $url, string $method = 'GET', array $headers = [], ?string $body = null,
               ?string $country = null, ?string $sessionId = null, ?string $redirect = null,
               ?string $requestId = null, ?float $timeout = null): Page
```

`$url` must be an absolute `http://` or `https://` URL with a host, a port (if any) from 1 to 65535, and no
whitespace or control characters. Nothing else in it is checked, and it is sent exactly as you give it, so
non-ASCII paths and hosts such as `https://example.com/żółw` pass through unchanged. Pass the rest as named
arguments:

| Argument | Type | Default | Purpose |
| --- | --- | --- | --- |
| `method` | `string` | `'GET'` | HTTP method for the target, sent upper-cased |
| `headers` | `array<string, string\|list<string>>` | `[]` | Headers for the target. A list sends the header once per item, in order. The order of the names is sent too; only the first 64 names are sent as the order (the service's limit), and the service places the rest after them |
| `body` | `?string` | `null` | Body bytes for the target |
| `country` | `?string` | `null` | Two-letter country code to fetch from, such as `'DE'`; sent; takes effect when the service honours it |
| `sessionId` | `?string` | `null` | Send calls from one exit address, see [Sessions](#sessions) |
| `redirect` | `?string` | `null` (follows redirects) | `'manual'` returns a redirect as the page instead of following it; `'follow'` is the default |
| `requestId` | `?string` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `timeout` | `?float` | the client's | Seconds this call may take, at least `90` |

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();

// A header with two values, in order
$client->fetch('https://httpbin.org/headers', headers: ['Accept' => ['text/html', 'application/json']]);
```

**Country.** `country` is sent with the request, lower-cased. It takes effect when the service honours it; check
the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header, so pages normally arrive uncompressed. If you
set one and the target answers with `gzip` or `deflate`, the body is decoded for you and `content-encoding` and
`content-length` are removed from `$page->headers`. Other encodings (`br`, `zstd`), bodies that fail to decode,
and bodies that would decode to more than 16 MiB are left as sent and keep their `content-encoding`, so
`$page->header('content-encoding') !== null` tells you the body is still encoded.

Arguments are checked before anything is sent: a bad URL, header name or value, id, country, redirect mode or
timeout throws `ValidationException` and nothing is sent.

## The `Page`

`fetch` returns a `DoubleCrawl\Page` for every answer from the target, a 404 or a 500 included. The target's
status and the service's verdict are separate. Properties are readonly.

| Member | Type | Meaning |
| --- | --- | --- |
| `status` | `int` | HTTP status the target answered with |
| `headers` | `array<string, list<string>>` | The target's headers plus the service's `X-DD-*` headers, names lower-cased, every value kept (`$page->headers['set-cookie']` lists each cookie) |
| `header($name)` | `?string` | First value of a header, looked up case-insensitively |
| `body` | `string` | The exact bytes of the body |
| `text()` | `string` | The body as UTF-8; invalid bytes become `U+FFFD` instead of failing |
| `json()` | `mixed` | The body parsed as JSON, objects as arrays; throws `JsonException` when it is not JSON |
| `outcome` | `?string` | `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `requestId` | `string` | Id of the call, to look it up in the console |
| `finalUrl` | `?string` | URL the page came from after redirects, when reported |
| `redirects` | `?int` | How many redirects were followed, when reported |
| `sessionId` | `?string` | The session the call used |
| `sessionState` | `?string` | `new`, `continued` or `rotated` |
| `retryAfterMs` | `?int` | How long the service advises waiting before asking again |
| `raiseForOutcome()` | `Page` | Returns the page when `delivered`; throws `AbsentException` or `RefusedException` otherwise |

```php
use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\AbsentException;

$client = new DoubleCrawl();
try {
    $page = $client->fetch('https://example.com/doublecrawl-sdk-missing')->raiseForOutcome();
    echo $page->text(), "\n";
} catch (AbsentException $e) {
    echo 'no such page: ', $e->page->status, "\n"; // no such page: 404
}
```

## Errors

Every exception the SDK throws is a `DoubleCrawl\Exception\DoubleCrawlException` (a `RuntimeException`), except
`$page->json()`, which throws `JsonException` for a body that is not JSON. The classes live in the
`DoubleCrawl\Exception` namespace.

| Class | When |
| --- | --- |
| `ValidationException` | A `fetch` argument was rejected locally; nothing was sent |
| `ConfigurationException` | A constructor argument, key or base URL is invalid (see [Configuration](#configuration)); or a call needs a key that is not set |
| `ApiConnectionException` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read |
| `ApiTimeoutException` | The call's timeout passed (a subclass of `ApiConnectionException`) |
| `ApiUnavailableException` | No router node was usable; `getPrevious()` is the last node's error, if any (a subclass of `ApiConnectionException`) |
| `AbsentException`, `RefusedException` | Thrown by `$page->raiseForOutcome()`; `$e->page` is the page |
| `ApiException` | The service answered with an error. Base of the classes below |
| `BadRequestException` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried |
| `AuthenticationException` | 401: the key is unknown or revoked |
| `InsufficientCreditsException` | 402 `credits_exhausted`: no credits left |
| `LimitReachedException` | Any other 402: the key's or agent's monthly credit limit is reached |
| `PermissionDeniedException` | 403: the key may not do this |
| `RateLimitException` | 429: too many requests |
| `TargetUnreachedException` | 502 `target_unreached`: the target could not be reached |
| `ServerException` | Any other 5xx |

An `ApiException` carries `status`, `errorCode` (a stable machine-readable string, `'unknown'` when none was
sent; PHP reserves `getCode()` for an integer), `getMessage()`, `requestId` and `retryAfterMs`. Messages
never contain your keys.

```php
use DoubleCrawl\DoubleCrawl;
use DoubleCrawl\Exception\ApiException;
use DoubleCrawl\Exception\InsufficientCreditsException;

$client = new DoubleCrawl();
try {
    $client->fetch('https://example.com/');
} catch (InsufficientCreditsException) {
    echo "top up at https://app.doublecrawl.com\n";
} catch (ApiException $e) {
    echo $e->status, ' ', $e->errorCode, ' ', $e->requestId, ' ', $e->retryAfterMs, "\n";
}
```

## Retries

The SDK retries a failed call at most `maxRetries` times (default `1`), only in the cases below.

**`fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection, for any method;
- no usable router node (`ApiUnavailableException`), as its last node's error would be, and for any method when
  no node was tried;
- a connection that broke off, was not made in time or gave no answer, a 5xx from something other than the
  service, or a `500` from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

A certificate that fails the check is never retried. With the default 95-second timeout, a retry fits only
when the first attempt failed within about 4 seconds; a later failure is returned as an error. A `GET` or
`HEAD` whose answer was lost may still have reached the target.

A retry carries the request id with `.r1`, `.r2`… appended. Everything else is returned or thrown as is, with
`retryAfterMs` set when the service advises a wait, so you decide when to ask again.

**Billing calls** retry `429` and `503`, waiting the `Retry-After` the service sends (at most 30 seconds), or
else 1 s, 2 s, 4 s and so on, never more than 30 s per wait. When the wait would run past the call's timeout,
the call does not wait: it throws the `RateLimitException` or `ServerException` with its `retryAfterMs`.

Pass `maxRetries: 0` to turn retries off.

## Timeouts

`fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`timeout`** (default 95 seconds) is for `fetch`. It must be at least 90 seconds, because the service may
  spend up to 85 seconds on one request. Set it on the client or per call.
- **`billingTimeout`** (default 30 seconds) is for `$client->billing` calls. It is set on the client only and can
  be any positive number of seconds. `timeout` never changes it.

A call that runs out of time throws `ApiTimeoutException`. Within that time, a `fetch` connect, its TLS
handshake included, has at most 5 seconds; one that is not done by then throws `ApiConnectionException`. With
`ext-curl` the deadline is exact. Without it, Guzzle's stream handler applies the time left to each read, so a
server that trickles bytes can keep a call past its timeout.

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl(timeout: 180.0, billingTimeout: 10.0);
$page = $client->fetch('https://example.com/', timeout: 240.0);
```

## Sessions

Calls with the same `sessionId` leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();
$first = $client->fetch('https://example.com/', sessionId: 'checkout-42');
$second = $client->fetch('https://example.com/', sessionId: 'checkout-42');
echo $first->sessionState, ' ', $second->sessionState, "\n"; // new continued
```

`sessionState` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. With `ext-curl`, `fetch` connects to
them by address itself, instead of leaving the choice to the system's resolver:

- **Finding them.** The first call reads the hostname's IPv4 addresses (A records) from DNS, within the system
  resolver's own time limits. After that a call asks one node for the current list before it sends, every 30
  seconds, every 5 seconds while a node is left out or the call waits. That request has at most 2 seconds, and is
  made only while the call has at least 92 seconds of its timeout left; otherwise a later call makes it. A script
  that makes a few calls therefore uses the DNS addresses; a long-running worker follows the list. An address
  leaves the list after three answers without it. While no address is known, calls go by hostname.
- **Sessions.** Calls with the same `sessionId` go to the same node while it is usable; calls without one are
  spread at random. A session also works on another node, so a move is not an error; the same node only lets the
  service reuse what it holds for the session.
- **Failures.** A node whose connection is refused, not made within 5 seconds (TLS handshake included), or
  fails the TLS handshake is left out for 5 seconds, then 10, 20 and 60 while it keeps failing, and the call
  moves on to the next node with the same request id: the first node never saw it. A connection that drops
  after the request was sent, or a call that runs out of time, is not moved to another node, because the node
  may have acted on it; it goes through the [retry rules](#retries). A move needs at least 90 seconds of the
  call's timeout left: after a connect that took the full 5 seconds, the default 95-second timeout leaves
  less, and the call throws `ApiUnavailableException`; a `timeout` of 100 leaves room to move on.
- **No usable node.** The call waits for one, at most 10 seconds and never so long that less than 90 seconds of
  its timeout would be left (with the default 95-second timeout, about 5 seconds), then throws
  `ApiUnavailableException`, whose `getPrevious()` is the last node's error.

The certificate is always checked against the base URL's host (its IP address when the base URL has one), never
against a node's address, and `Host` is that host. The list of nodes and their health belong to one client
object, and live as long as it does: in a worker, create one client and reuse it.

Routing applies when `baseUrl` is `https` with a hostname (not an IP address or `localhost`). Calls go by
hostname instead when the Guzzle client would not send them through curl as they are: see
[Your own Guzzle client](#your-own-guzzle-client). They also go by hostname when a proxy applies: Guzzle's
`proxy` option for the base URL's scheme, or `https_proxy`, `HTTPS_PROXY`, `all_proxy` or `ALL_PROXY` (for an
`http://` base URL, `http_proxy` and `HTTP_PROXY`) in the environment, read with `getenv()` on every call, also
when `no_proxy` would exclude the host. The `nodes` argument overrides the default:

```php
use DoubleCrawl\DoubleCrawl;

// Only these nodes, never refreshed; also with an http:// baseUrl.
$pinned = new DoubleCrawl(nodes: ['192.0.2.10', '192.0.2.11']);
// By hostname, as without routing.
$plain = new DoubleCrawl(nodes: []);
echo $plain->fetch('https://example.com/')->status, "\n"; // 200
```

A proxy wins over `nodes`. Billing calls always go by hostname.

## Billing

`$client->billing` reads the account of the billing key. Results are readonly objects in the
`DoubleCrawl\Model` namespace. Credits are `int`s, timestamps are `DateTimeImmutable`s, and days are
`DateTimeImmutable`s at midnight UTC.

| Method | Returns |
| --- | --- |
| `balance()` | `Balance`: `total` and `lots`, each a `Lot` (`id, source, amount, remaining, expiresAt, createdAt`) |
| `usage(?DateTimeInterface $from = null, ?DateTimeInterface $to = null, bool $byDay = false)` | `Usage`: `from`, `to`, `by`, `items` (`UsageItem`: `keyId, agentId, name, day, requests, credits`) and `totals` (`UsageTotals`: `requests, credits`) |
| `invoices(?string $cursor = null)` | `InvoicePage`: `items` (`Invoice`: `id, date, number, description, amountCents, status, pdfUrl, hostedUrl`) and `nextCursor` |
| `keys()` | `list<Key>`: `id, name, owner, status, createdAt, lastUsedAt`; the key itself is never returned |
| `agents()` | `list<Agent>`: `id, name, client, owner, status, createdAt, lastUsedAt` |

`usage` reports one item per key or agent, or per key or agent and day with `byDay: true`. `$from` and `$to` are
sent as the date they show (`Y-m-d` in their own timezone); `$from` is inclusive and **`$to` is exclusive**.
Without them the service reports the last 30 days, today included.

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();

// Credits spent per day in November 2026
$usage = $client->billing->usage(
    from: new DateTimeImmutable('2026-11-01'),
    to: new DateTimeImmutable('2026-12-01'),
    byDay: true,
);
foreach ($usage->items as $item) {
    echo $item->day?->format('Y-m-d'), ' ', $item->name, ' ', $item->credits, "\n";
}
echo 'total ', $usage->totals->credits, "\n";

// Every invoice, page by page
$cursor = null;
do {
    $invoices = $client->billing->invoices($cursor);
    foreach ($invoices->items as $invoice) {
        echo $invoice->date->format('Y-m-d'), ' ', $invoice->amountCents, ' ', $invoice->status, "\n";
    }
    $cursor = $invoices->nextCursor;
} while ($cursor !== null);
```

Billing errors map to the same classes as above (a bad billing key is an `AuthenticationException`); they carry
no request id.

## Your own Guzzle client

Pass a `GuzzleHttp\ClientInterface` as `httpClient` to send through a proxy, your own certificates or extra
middleware:

```php
use DoubleCrawl\DoubleCrawl;
use GuzzleHttp\Client;

$client = new DoubleCrawl(httpClient: new Client(['proxy' => 'http://proxy.example.com:3128']));
echo $client->fetch('https://example.com/')->status, "\n"; // 200
```

The SDK sets these request options on every request, so the client's own values for them do not apply:
`timeout` (the time left in the call), `http_errors`, `allow_redirects` and `decode_content` (off). With
`ext-curl` it also sets its own `curl` option array, which replaces one set on your client: `CURLOPT_RESOLVE`,
proxy or certificate settings made through `curl` are dropped, so use Guzzle's `proxy`, `verify` and `cert`
options instead. On PHP 8.4 and later with libcurl 7.80 or newer (for `CURLOPT_PREREQFUNCTION`) that array lets
curl reuse a connection idle for at most 4 seconds, well under the router's 2-minute idle timeout, and stops curl
from sending a request a second time on its own: where curl would send it again on a new connection after a
reused one closed without an answer, the call throws `ApiConnectionException` instead, retried only under the
[retry rules](#retries). Middleware that sends a request again through the same handler (Guzzle's
`RetryMiddleware`, for example) fails with a connection error on PHP 8.4 and later; use the SDK's `maxRetries`
instead.
Earlier PHP versions and older libcurl cannot stop that second send, so there the array makes each request use a
fresh connection. For a request to a router node the array also holds `CURLOPT_CONNECT_TO`, `fetch` sets
`connect_timeout` (5 seconds), and a send on a connection to any other address than that node fails as a
connection error instead of reaching another node.

`fetch` sends to the [router nodes](#router-nodes) only through a `GuzzleHttp\Client` whose handler is one of
Guzzle's curl handlers (`CurlHandler`, `CurlMultiHandler`, or Guzzle's default, which picks them), with no
`proxy` for the base URL's scheme, no `stream` option and no `curl` option array of its own. Any other client, a
`MockHandler` or the stream handler for example, sends by hostname. A `curl` array on the client is not merged:
the SDK's own array replaces it as before, and the client sends by hostname. Middleware runs as usual; one that
changes the `curl` request option can undo the node choice.

## Testing your code

`DoubleCrawl`, `Page` and the result objects are `final`. To test code that uses the SDK, give the client a
Guzzle client with a `MockHandler` that answers the way the service does: a target page carries
`X-DD-Answered-By: target` and `X-DD-Target-Outcome`.

```php
use DoubleCrawl\DoubleCrawl;
use GuzzleHttp\Client;
use GuzzleHttp\Handler\MockHandler;
use GuzzleHttp\HandlerStack;
use GuzzleHttp\Psr7\Response;

$mock = new MockHandler([
    new Response(200, ['X-DD-Answered-By' => 'target', 'X-DD-Target-Outcome' => 'delivered'], '<h1>Hi</h1>'),
]);
$client = new DoubleCrawl(apiKey: 'ddr_test', httpClient: new Client(['handler' => HandlerStack::create($mock)]));
echo $client->fetch('https://example.com/')->text(), "\n"; // <h1>Hi</h1>
```

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
