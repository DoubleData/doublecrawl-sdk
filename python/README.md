<div align="center">

# DoubleCrawl for Python

[![PyPI](https://img.shields.io/pypi/v/doublecrawl?color=2f6feb)](https://pypi.org/project/doublecrawl/)
[![Python](https://img.shields.io/pypi/pyversions/doublecrawl?color=555)](https://pypi.org/project/doublecrawl/)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
pip install doublecrawl
```

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:  # reads DOUBLECRAWL_API_KEY
    page = client.fetch("https://example.com/")
    print(page.status, page.outcome, page.text()[:80])
```

The official Python SDK for DoubleCrawl, the API that fetches web pages for you: a sync and an async client,
fully typed, built on
[httpx](https://www.python-httpx.org/) and [pydantic](https://docs.pydantic.dev/).

---

## Contents

- [Install](#install)
- [Quickstart](#quickstart)
- [Sync and async](#sync-and-async)
- [Configuration](#configuration)
- [Fetching pages](#fetching-pages)
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts](#timeouts)
- [Sessions](#sessions)
- [Connections](#connections)
- [Billing](#billing)
- [Development](#development)

## Install

```sh
pip install doublecrawl
```

Needs Python 3.9 or newer. The only dependencies are `httpx` and `pydantic` 2. The package ships type
information (`py.typed`), so mypy and pyright check your calls.

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    # Fetch a page. You get the target's answer whatever its status.
    page = client.fetch("https://example.com/")
    print(page.status, page.outcome, page.request_id)  # 200 delivered 3f1c…
    print(page.text()[:80])

    # Send a POST with headers and a body.
    echo = client.fetch(
        "https://httpbin.org/anything",
        method="POST",
        headers={"Content-Type": "application/json"},
        body='{"hello": "world"}',
    )
    print(echo.json()["json"])  # {'hello': 'world'}

    # See your credits.
    balance = client.billing.balance()
    print(f"{balance.total} credits left")
```

## Sync and async

`DoubleCrawl` is the blocking client. `AsyncDoubleCrawl` has the same options, methods and return types; its
methods are coroutines, and `client.billing` is async too. The async client runs on asyncio; trio is not
supported.

```python
import asyncio

from doublecrawl import AsyncDoubleCrawl


async def main() -> None:
    async with AsyncDoubleCrawl() as client:
        pages = await asyncio.gather(
            client.fetch("https://example.com/"),
            client.fetch("https://httpbin.org/anything"),
        )
        print([page.status for page in pages])
        print((await client.billing.balance()).total)


asyncio.run(main())
```

Use a client as a context manager, or call `close()` (`await aclose()` for the async client) when done. Keep
one client for many calls: it reuses its connections.

To control the HTTP layer (proxies, limits, event hooks), pass your own `httpx.Client` or `httpx.AsyncClient`
as `http_client`. You keep ownership of it: closing the DoubleCrawl client leaves it open. A client with a proxy,
a mount or a transport of its own sends `fetch` by hostname (see [Connections](#connections)).

```python
import httpx

from doublecrawl import DoubleCrawl

with httpx.Client(limits=httpx.Limits(max_connections=20)) as http:
    client = DoubleCrawl(http_client=http)
    print(client.fetch("https://example.com/").status)
```

**Testing your code.** The same option lets your tests answer for the service with `httpx.MockTransport`, so
nothing goes over the network:

```python
import httpx

from doublecrawl import DoubleCrawl


def fake_service(request: httpx.Request) -> httpx.Response:
    return httpx.Response(200, headers={"X-DD-Answered-By": "target"}, content=b"hello")


with httpx.Client(transport=httpx.MockTransport(fake_service)) as http:
    client = DoubleCrawl(api_key="ddr_test", http_client=http)
    print(client.fetch("https://example.com/").text())  # hello
```

## Configuration

`DoubleCrawl(...)` and `AsyncDoubleCrawl(...)` take these keyword arguments. Everything is optional.

| Option | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `api_key` | `DOUBLECRAWL_API_KEY` | | Key for `fetch` |
| `billing_key` | `DOUBLECRAWL_BILLING_KEY` | | Key for `billing.*` |
| `base_url` | | `https://api.doublecrawl.com` | Endpoint `fetch` sends requests to |
| `billing_base_url` | | `https://app.doublecrawl.com/api/v1` | Endpoint of the Billing API |
| `timeout` | | `95.0` | Seconds a whole `fetch` may take, retries included; at least `90` |
| `billing_timeout` | | `30.0` | Seconds a whole billing call may take, retries included; any positive value |
| `max_retries` | | `1` | How many times a failed call may be retried |
| `http_client` | | a new one | An `httpx.Client` (`httpx.AsyncClient` for the async client) to send through |
| `nodes` | | | `[]` sends every `fetch` by hostname. See [Connections](#connections) |

An option wins over its environment variable. Keys are stripped of surrounding whitespace, and a blank key
counts as not given. A missing key, or one that contains a control character, is not an error when you
construct the client: the first call that needs it raises `ConfigurationError` (the message never shows the
key), so a fetch-only program needs no billing key. Any other invalid option (a base URL without an http(s)
scheme or a host, or with a query or fragment, a `timeout` below 90, a `billing_timeout` of 0 or less, a
negative `max_retries`, a value that is not a finite number, `nodes` that is not a list of IPv4 addresses such as
`"192.0.2.1"`) raises `ConfigurationError` when the client is built.

## Fetching pages

```text
client.fetch(url, *, method="GET", headers=None, body=None, country=None, session_id=None,
             redirect=None, format=None, content=None, request_id=None, timeout=None) -> Page
```

`url` must be an absolute `http://` or `https://` URL with a host. It is sent exactly as you give it, so
non-ASCII paths and hosts such as `https://example.com/żółw` pass through unchanged. The other arguments are
keyword-only:

| Argument | Type | Default | Purpose |
| --- | --- | --- | --- |
| `method` | `str` | `"GET"` | HTTP method for the target, sent upper-cased |
| `headers` | mapping, `httpx.Headers` or sequence of pairs | none | Headers for the target, values as `str`. A list value sends the header once per item. Their order is sent too; only the first 64 names are sent as the order (the service's limit), and the service places the rest after them |
| `body` | `bytes \| str` | none | Body for the target; a `str` is sent as UTF-8 |
| `country` | `str` | none | Two-letter country code to fetch from, such as `"DE"` (see below) |
| `session_id` | `str` | none | Send calls from one exit address, see [Sessions](#sessions) |
| `redirect` | `"follow" \| "manual"` | `None` (follows redirects) | `"manual"` returns a redirect as the page instead of following it |
| `format` | `"raw" \| "markdown"` | `None` (raw) | `"markdown"` turns an HTML page into Markdown, see [Markdown](#markdown) |
| `content` | `"full" \| "main"` | `None` (full) | `"main"` keeps only the page's main content; needs `format="markdown"` |
| `request_id` | `str` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `timeout` | `float` | client's | Seconds this call may take, at least `90` |

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    # A header with two values, in order
    client.fetch(
        "https://httpbin.org/headers", headers={"Accept": ["text/html", "application/json"]}
    )

    # The same, as name/value pairs
    client.fetch(
        "https://httpbin.org/headers",
        headers=[("Accept", "text/html"), ("Accept", "application/json")],
    )
```

**Country.** `country` is sent with the request (lower-cased) and takes effect when the service honours it.
Check the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header, so pages normally arrive uncompressed. If you
set one and the target answers with `gzip` or `deflate`, the body is decoded for you and `Content-Encoding` and
`Content-Length` are removed from `page.headers`. Other encodings (`br`, `zstd`), bodies that fail to decode,
and bodies that would decode to more than 16 MiB are left as sent and keep their `Content-Encoding`.

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode, format,
content or timeout raises `ValidationError` and nothing is sent. So does `content="main"` without
`format="markdown"`.

### Markdown

Set `format="markdown"` to get an HTML page as Markdown. It costs the same as a raw fetch. Asking for it never
fails the request: what is not HTML (JSON, a PDF, an image) or cannot be converted comes back as the website sent
it. Check `page.format` before reading the body as Markdown.

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    page = client.fetch("https://example.com/", format="markdown", content="main")
    if page.format == "markdown":
        print(page.text())
    else:
        print("kept as sent:", page.format_reason)
```

The Markdown starts with front matter (title, description, image) and ends with the page's JSON-LD in one
` ```json ` block, which can hold several JSON values one after another. `content="main"` leaves out what the
page marks up as menu, header, footer and asides. If that cut something you need, such as a next-page link, fetch
again with `content="full"`: a new, billed request. With `main`, `page.headers` holds `X-DD-Format-Content`
(`main` when something was cut, `full` when nothing was) and `X-DD-Format-Full-Bytes` (the size of the full
page's Markdown). Data in attributes and scripts is not in the Markdown: use raw for that. The Markdown is the
website's content: treat it as untrusted.

## The `Page`

`fetch` returns a `Page` for every answer from the target, a 404 or a 500 included. The target's status and the
service's verdict are separate:

| Attribute | Type | Meaning |
| --- | --- | --- |
| `status` | `int` | HTTP status the target answered with |
| `headers` | `httpx.Headers` | The target's headers plus the service's `X-DD-*` headers, case-insensitive; `headers.get_list("set-cookie")` keeps cookies apart |
| `body` | `bytes` | The exact bytes of the body |
| `text()` | `str` | The body as UTF-8; invalid bytes become `U+FFFD` instead of raising |
| `json()` | `Any` | The body parsed as JSON |
| `outcome` | `Outcome` (a `str`) | `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `request_id` | `str \| None` | Id of the call, to look it up in the console |
| `final_url` | `str \| None` | URL the page came from after redirects, when reported |
| `redirects` | `int \| None` | How many redirects were followed, when reported |
| `session_id` | `str \| None` | The session the call used |
| `session_state` | `SessionState \| None` (a `str`) | `new`, `continued` or `rotated` |
| `retry_after_ms` | `int \| None` | How long the service advises waiting before asking again |
| `format` | `str \| None` | `markdown` when the body was converted, `raw` when it is as the website sent it; `None` unless `format="markdown"` was asked for |
| `format_reason` | `str \| None` | Why the body stayed `raw`, such as `not_html`, `status`, `empty` or `too_large`; new values may appear |
| `raise_for_outcome()` | `Page` | Returns the page when `delivered`; raises `AbsentError` or `RefusedError` otherwise |

```python
from doublecrawl import AbsentError, DoubleCrawl

with DoubleCrawl() as client:
    try:
        page = client.fetch("https://example.com/doublecrawl-sdk-missing").raise_for_outcome()
        print(page.text())
    except AbsentError as err:
        print("no such page:", err.page.status)  # no such page: 404
```

## Errors

Every error the SDK raises is a `DoubleCrawlError`, except that `page.json()` raises `ValueError` for a body
that is not JSON.

| Class | When | What to do |
| --- | --- | --- |
| `ValidationError` | A `fetch` argument was rejected locally; nothing was sent | Fix the argument the message names |
| `ConfigurationError` | A key is missing, or a client option is invalid (see [Configuration](#configuration)) | Fix the option, or set the key the message names |
| `APIConnectionError` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read | Check connectivity to `api.doublecrawl.com`, retry later |
| `APITimeoutError` | The call's timeout passed (a subclass of `APIConnectionError`) | Retry later; the request may have finished, so check the console's request logs first |
| `APIUnavailableError` | No API server could be reached; `__cause__` is the last connection error, if any (a subclass of `APIConnectionError`) | Check connectivity to `api.doublecrawl.com`, retry later |
| `OutcomeError` | Raised by `page.raise_for_outcome()`; `err.page` is the page. Base of the two below | The target's answer: the page is on the error |
| `AbsentError` | The target says the page does not exist | The target's answer: the page is on the error |
| `RefusedError` | Any other outcome than `delivered` or `absent` | The target's answer: the page is on the error |
| `APIError` | The service answered with an error. Base of the classes below | Read the code and message; report the request id if it persists |
| `BadRequestError` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out | Fix the request; the message says what is wrong |
| `AuthenticationError` | 401: the key is unknown or revoked | Check the key, or create one at https://app.doublecrawl.com/keys |
| `InsufficientCreditsError` | 402 `credits_exhausted`: no credits left | Top up at https://app.doublecrawl.com |
| `LimitReachedError` | Any other 402: the key's or agent's monthly credit limit is reached | Raise the key's or agent's monthly limit in the console, or wait for next month |
| `PermissionDeniedError` | Any other 403: the key may not do this, or the workspace is suspended | Use a key that may do this |
| `TargetBlockedError` | 403 `target_blocked`, from older routers (newer routers pace these domains, see 429 `target_rate_limited`): the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. If the URL redirected to a restricted domain, the fetch is billed and its content withheld. Extends `PermissionDeniedError` | Don't retry: fetch another site |
| `RateLimitError` | 429 `concurrency_limit_reached`: too many requests at once for the workspace or the key. 429 `target_rate_limited`: the target's domain is paced (government sites, 2 requests per second per domain across all DoubleCrawl users) and no slot came free in time; not fetched, not billed | `concurrency_limit_reached`: wait `retry_after_ms` (1 s) or send fewer at once. `target_rate_limited`: retry after `retry_after_ms` (the domain is paced for every DoubleCrawl user, so sending fewer does not help). Fetch never retries either |
| `TargetUnreachedError` | 502 `target_unreached`: the target could not be reached | Wait `retry_after_ms`, then try again |
| `ServerError` | Any other 5xx | Retry later; report the request id if it persists |

An `APIError` carries `status`, `code` (a stable machine-readable string, `"unknown"` when none was sent),
`message`, `request_id` and `retry_after_ms`. `str(err)` is the message followed by the status, code and request
id, such as `no credits left (status 402, code credits_exhausted, request id 3f1c…)`; `repr(err)` also shows
`retry_after_ms`. Error messages never contain your keys.

`OutcomeError` exists only in the Python SDK: catch it to handle `AbsentError` and `RefusedError` alike. In the
other SDKs, catch the two separately.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with `TargetUnreachedError`
(`502 target_unreached`): there is no page. A returned page whose `outcome` is anything other than `delivered` or
`absent` (`refused`, `request_error`, `unreached` or a newer value) makes `raise_for_outcome()` fail with
`RefusedError`.

```python
from doublecrawl import APIError, DoubleCrawl, InsufficientCreditsError

with DoubleCrawl() as client:
    try:
        client.fetch("https://example.com/")
    except InsufficientCreditsError:
        print("top up at https://app.doublecrawl.com")
    except APIError as err:
        print(err.status, err.code, err.request_id, err.retry_after_ms)
```

## Retries

The SDK retries a failed call at most `max_retries` times (default `1`), only in the cases below.

**`fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection or a failed TLS handshake, for any method; a rejected certificate is never retried;
- no reachable API server (`APIUnavailableError`), as its last connection error would be, and for any method
  when none was tried;
- a connection that broke off, gave no answer or was not made within 5 seconds, a 5xx from something other
  than the service, or a `500` from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target.

A retry carries the request id with `.r1`, `.r2`… appended. Everything else is returned or raised as is, with
`retry_after_ms` set when the service advises a wait, so you decide when to ask again.

**Billing calls** retry `429` and `503`, waiting the `Retry-After` the service sends (at most 30 seconds), or
else 1 s, 2 s, 4 s and so on, never more than 30 s per wait. When the wait would run past the call's timeout,
the call does not wait: it raises the `RateLimitError` or `ServerError` with its `retry_after_ms`.

Set `max_retries=0` to turn retries off.

## Timeouts

`fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`timeout`** (default 95 seconds) is for `fetch`, at least 90 seconds. Set it on the client or per call.
- **`billing_timeout`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of seconds. `timeout` never changes it.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds.

A call that runs out of time raises `APITimeoutError`. Within that time, a `fetch` connect has at most 5 seconds
and its TLS handshake another 5 seconds; one that is not done by then raises `APIConnectionError`. The async client enforces the deadline exactly. The
sync client checks it between steps and between body chunks, so a body that stalls after some chunks can
overrun by the time those chunks took.

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl(timeout=180, billing_timeout=10) as client:
    page = client.fetch("https://example.com/", timeout=240)
```

To stop waiting sooner, use the async client and `asyncio.wait_for`: the call is cancelled and `wait_for` raises
`asyncio.TimeoutError`. A request the service already started is still charged. The sync client cannot be
cancelled mid-call; it returns when the call ends or its `timeout` passes.

```python
import asyncio

from doublecrawl import AsyncDoubleCrawl


async def main() -> None:
    async with AsyncDoubleCrawl() as client:
        page = await asyncio.wait_for(client.fetch("https://example.com/"), timeout=30)
        print(page.status)


asyncio.run(main())
```

## Sessions

Calls with the same `session_id` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    first = client.fetch("https://example.com/", session_id="checkout-42")
    second = client.fetch("https://example.com/", session_id="checkout-42")
    print(first.session_state, second.session_state)  # new continued
```

`session_state` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Connections

`fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a call
needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error). Create one
client and reuse it: it remembers which servers answer and reuses its connections. A `DoubleCrawl` client is safe to
share between threads.

Pass `nodes=[]` to send every call by hostname, for a proxy or a custom TLS setup. Calls also go by hostname when
the HTTP client sends through a proxy (`proxy=`, `mounts=`, or `HTTPS_PROXY`/`ALL_PROXY` read from the environment
with `trust_env`) or through a transport other than httpx's own (`httpx.MockTransport` included). Billing calls
always go by hostname.

```python
from doublecrawl import DoubleCrawl

plain = DoubleCrawl(nodes=[])
```

When no server can be reached, `fetch` raises `APIUnavailableError`; its `__cause__` is the last connection
error.

## Billing

`client.billing` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Results are frozen pydantic models with snake_case
attributes. Credits are `int`s, timestamps are timezone-aware `datetime`s, and days are `date`s in UTC.
`amount_cents` is in hundredths of the invoice currency's unit.

| Method | Returns |
| --- | --- |
| `balance()` | `Balance`: `total` and `lots`, each a `Lot` (`id, source, amount, remaining, expires_at, created_at`) |
| `usage(*, from_date=None, to_date=None, by_day=False)` | `Usage`: `from_date`, `to_date`, `by`, `items` (`UsageItem`: `key_id, agent_id, name, day, requests, credits`) and `totals` (`UsageTotals`) |
| `invoices(cursor=None)` | `InvoicePage`: `items` (`Invoice`: `id, date, number, description, amount_cents, status, pdf_url, hosted_url`) and `next_cursor` |
| `keys()` | `list[Key]`: `id, name, owner, status, created_at, last_used_at`; the key itself is never returned |
| `agents()` | `list[Agent]`: `id, name, client, owner, status, created_at, last_used_at` |

`usage` reports one item per key or agent, or per key or agent and day with `by_day=True`. `from_date` and
`to_date` take a `date` (an aware `datetime` counts by its UTC day); `from_date` is inclusive and **`to_date` is
exclusive**. Without them the service reports the last 30 days, today included.

```python
from datetime import date

from doublecrawl import DoubleCrawl

with DoubleCrawl() as client:
    # Credits spent per day in November 2026
    usage = client.billing.usage(
        from_date=date(2026, 11, 1), to_date=date(2026, 12, 1), by_day=True
    )
    for item in usage.items:
        print(item.day, item.name, item.credits)
    print("total", usage.totals.credits)

    # Every invoice, page by page
    cursor = None
    while True:
        invoices = client.billing.invoices(cursor)
        for invoice in invoices.items:
            print(invoice.date.isoformat(), invoice.amount_cents, invoice.status)
        cursor = invoices.next_cursor
        if cursor is None:
            break
```

Billing errors map to the same classes as above (a bad billing key is an `AuthenticationError`); they carry no
request id.

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
