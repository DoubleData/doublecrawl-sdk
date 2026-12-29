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
  - [Markdown](#markdown)
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts](#timeouts)
- [Sessions](#sessions)
- [Connections](#connections)
- [Billing](#billing)
- [Your own Guzzle client](#your-own-guzzle-client)
- [Testing your code](#testing-your-code)
- [Development](#development)

## Install

```sh
composer require doublecrawl/doublecrawl-sdk
```

Needs PHP 8.1 or newer with the `json` and `zlib` extensions. It depends on `guzzlehttp/guzzle` 7.9 or newer
(and the PSR-7 interfaces it uses). With `ext-curl` installed (the usual case), Guzzle sends through curl.
The key arguments carry `#[\SensitiveParameter]`, which keeps them out of exception traces from PHP 8.2 on.

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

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

Keep one client for many calls (see [Connections](#connections)). Its connections close when the client object is
freed, so there is nothing to close.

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
| `nodes` | | | `[]` sends every `fetch` by hostname. See [Connections](#connections) |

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
               ?string $requestId = null, ?float $timeout = null, ?string $format = null,
               ?string $content = null): Page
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
| `format` | `?string` | `null` (the page as sent) | `'markdown'` asks for the page as Markdown, see [Markdown](#markdown); `'raw'` is the default |
| `content` | `?string` | `null` (the whole page) | `'main'` leaves out the page's menus, header, footer and asides; needs `format: 'markdown'`. `'full'` is the default |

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

Arguments are checked before anything is sent: a bad URL, header name or value, id, country, redirect mode,
format, content (`'main'` without `'markdown'` too) or timeout throws `ValidationException` and nothing is sent.

### Markdown

`format: 'markdown'` asks for the page as Markdown. It costs the same as the raw page. The text starts with
front matter (title, description, image); the page's JSON-LD, if any, follows it in one `json` code block,
which can hold several JSON values one after another. `content: 'main'` also leaves out what the page marks up as
menus, header, footer and asides; if that cuts something you need, such as a next-page link, fetch again
without it (a new, billed request).

Asking for Markdown never fails a request: a body that is not HTML (JSON, a PDF, an image) or cannot be
converted comes back as the website sent it. So check `$page->format` before reading the body as Markdown;
`$page->formatReason` says why it was not converted. Data in attributes and scripts is not in the Markdown:
fetch the raw page for that. The Markdown is the website's content, so treat it as untrusted.

```php
use DoubleCrawl\DoubleCrawl;

$client = new DoubleCrawl();
$page = $client->fetch('https://example.com/', format: 'markdown', content: 'main');
if ($page->format === 'markdown') {
    $markdown = $page->text();
} else {
    $html = $page->body; // as the website sent it; $page->formatReason says why
}
```

With `content: 'main'`, the `X-DD-Format-Content` header is `main` when something was cut and `full` when
nothing was, and `X-DD-Format-Full-Bytes` is the size of the whole page's Markdown: read them with
`$page->header()`.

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
| `outcome` | `?string` | One of the `Page::OUTCOME_*` constants: `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `requestId` | `string` | Id of the call, to look it up in the console |
| `finalUrl` | `?string` | URL the page came from after redirects, when reported |
| `redirects` | `?int` | How many redirects were followed, when reported |
| `sessionId` | `?string` | The session the call used |
| `sessionState` | `?string` | `new`, `continued` or `rotated` (`Page::SESSION_*`) |
| `retryAfterMs` | `?int` | How long the service advises waiting before asking again |
| `format` | `?string` | `markdown` when the body was converted, `raw` when it is as the website sent it, `null` when Markdown was not asked for; new values may appear. See [Markdown](#markdown) |
| `formatReason` | `?string` | Why the body is `raw`, such as `not_html`, `too_large` or `busy`; new values may appear |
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

| Class | When | What to do |
| --- | --- | --- |
| `ValidationException` | A `fetch` argument was rejected locally; nothing was sent | Fix the argument the message names |
| `ConfigurationException` | A constructor argument, key or base URL is invalid (see [Configuration](#configuration)); or a call needs a key that is not set | Fix the option, or set the key the message names |
| `ApiConnectionException` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read | Check connectivity to `api.doublecrawl.com`, retry later |
| `ApiTimeoutException` | The call's timeout passed (a subclass of `ApiConnectionException`) | Retry later; the request may have finished, so check the console's request logs first |
| `ApiUnavailableException` | No API server could be reached; `getPrevious()` is the last connection error, if any (a subclass of `ApiConnectionException`) | Check connectivity to `api.doublecrawl.com`, retry later |
| `AbsentException`, `RefusedException` | Thrown by `$page->raiseForOutcome()`; `$e->page` is the page | The target's answer: the page is on the error |
| `ApiException` | The service answered with an error. Base of the classes below | Read the code and message; report the request id if it persists |
| `BadRequestException` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out | Fix the request; the message says what is wrong |
| `AuthenticationException` | 401: the key is unknown or revoked | Check the key, or create one at https://app.doublecrawl.com/keys |
| `InsufficientCreditsException` | 402 `credits_exhausted`: no credits left | Top up at https://app.doublecrawl.com |
| `LimitReachedException` | Any other 402: the key's or agent's monthly credit limit is reached | Raise the key's or agent's monthly limit in the console, or wait for next month |
| `PermissionDeniedException` | Any other 403: the key may not do this, or the workspace is suspended | Use a key that may do this |
| `TargetBlockedException` | 403 `target_blocked`, from older routers (newer routers pace these domains, see 429 `target_rate_limited`): the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. If the URL redirected to a restricted domain, the fetch is billed and its content withheld. Extends `PermissionDeniedException` | Don't retry: fetch another site |
| `RateLimitException` | 429 `concurrency_limit_reached`: too many requests at once for the workspace or the key. 429 `target_rate_limited`: the target's domain is paced (government sites, 2 requests per second per domain across all DoubleCrawl users) and no slot came free in time; not fetched, not billed | `concurrency_limit_reached`: wait `retryAfterMs` (1 s) or send fewer at once. `target_rate_limited`: retry after `retryAfterMs` (the domain is paced for every DoubleCrawl user, so sending fewer does not help). Fetch never retries either |
| `TargetUnreachedException` | 502 `target_unreached`: the target could not be reached | Wait `retryAfterMs`, then try again |
| `ServerException` | Any other 5xx | Retry later; report the request id if it persists |

An `ApiException` carries `status`, `errorCode` (a stable machine-readable string, `'unknown'` when none was
sent; PHP reserves `getCode()` for an integer), `getMessage()`, `requestId` and `retryAfterMs`. Its message ends
with the status, code and request id, such as `no credits left (status 402, code credits_exhausted, request id
3f1c…)`. Messages never contain your keys.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with
`TargetUnreachedException` (`502 target_unreached`): there is no page. A returned page whose `outcome` is anything
other than `delivered` or `absent` (`refused`, `request_error`, `unreached` or a newer value) makes
`raiseForOutcome()` fail with `RefusedException`.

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
- no reachable API server (`ApiUnavailableException`), as its last connection error would be, and for any method
  when none was tried;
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

- **`timeout`** (default 95 seconds) is for `fetch`, at least 90 seconds. Set it on the client or per call.
- **`billingTimeout`** (default 30 seconds) is for `$client->billing` calls. It is set on the client only and can
  be any positive number of seconds. `timeout` never changes it.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds. PHP has no way to cancel a call: it
returns when the answer arrives or its timeout passes.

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

Calls with the same `sessionId` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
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

## Connections

With `ext-curl`, `fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does
not answer. A server that refuses the connection is skipped at once. One that does not connect within 5 seconds is
skipped by later calls; the same call moves on to another server only when its timeout is at least 100 seconds,
because a call needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable
error). Create one client and reuse it, in a worker especially: it remembers which servers answer, and on PHP 8.4 or
later with libcurl 7.80 or newer it keeps its connections open between calls and reuses them, each idle for at most
4 seconds, well under the server's idle timeout. Without `ext-curl`, calls go by hostname.

Pass `nodes: []` to send every call by hostname, for a proxy or a custom TLS setup. Calls also go by hostname
when the Guzzle client would not send them through curl as they are (see
[Your own Guzzle client](#your-own-guzzle-client)), or when a proxy applies: Guzzle's `proxy` option for the base
URL's scheme, or `https_proxy`, `HTTPS_PROXY`, `all_proxy` or `ALL_PROXY` (for an `http://` base URL, `http_proxy`
and `HTTP_PROXY`) in the environment. Billing calls always go by hostname.

```php
use DoubleCrawl\DoubleCrawl;

$plain = new DoubleCrawl(nodes: []);
echo $plain->fetch('https://example.com/')->status, "\n"; // 200
```

When no server can be reached, `fetch` throws `ApiUnavailableException`; its `getPrevious()` is the last
connection error.

## Billing

`$client->billing` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Results are readonly objects in the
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
curl reuse a connection idle for at most 4 seconds, well under the server's idle timeout, and stops curl
from sending a request a second time on its own: where curl would send it again on a new connection after a
reused one closed without an answer, the call throws `ApiConnectionException` instead, retried only under the
[retry rules](#retries). Middleware that sends a request again through the same handler (Guzzle's
`RetryMiddleware`, for example) fails with a connection error on PHP 8.4 and later; use the SDK's `maxRetries`
instead.
Earlier PHP versions and older libcurl cannot stop that second send, so there the array makes each request use a
fresh connection. For a request to an API server the array also holds `CURLOPT_CONNECT_TO`, `fetch` sets
`connect_timeout` (5 seconds), and a send on a connection to any other address than that server fails as a
connection error instead of reaching another one.

`fetch` spreads calls over the [API servers](#connections) only through a `GuzzleHttp\Client` whose handler is one of
Guzzle's curl handlers (`CurlHandler`, `CurlMultiHandler`, or Guzzle's default, which picks them), with no
`proxy` for the base URL's scheme, no `stream` option and no `curl` option array of its own. Any other client, a
`MockHandler` or the stream handler for example, sends by hostname. A `curl` array on the client is not merged:
the SDK's own array replaces it as before, and the client sends by hostname. Middleware runs as usual; one that
changes the `curl` request option can undo the server choice.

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

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
