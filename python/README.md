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
- [Router nodes](#router-nodes)
- [Billing](#billing)

## Install

```sh
pip install doublecrawl
```

Needs Python 3.9 or newer. The only dependencies are `httpx` and `pydantic` 2. The package ships type
information (`py.typed`), so mypy and pyright check your calls.

You need two keys from the [console](https://app.doublecrawl.com): an **API key** (`ddr_…`) to fetch pages and,
if you read credits, usage or invoices from code, a **Billing API key** (`dcb_…`), called the billing key below.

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
a mount or a transport of its own sends `fetch` by hostname (see [Router nodes](#router-nodes)).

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
| `nodes` | | | IPv4 addresses of the router nodes `fetch` uses instead of finding them; `[]` sends by hostname. See [Router nodes](#router-nodes) |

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
             redirect=None, request_id=None, timeout=None) -> Page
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

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode or timeout
raises `ValidationError` and nothing is sent.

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
| `outcome` | `str` | `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `request_id` | `str \| None` | Id of the call, to look it up in the console |
| `final_url` | `str \| None` | URL the page came from after redirects, when reported |
| `redirects` | `int \| None` | How many redirects were followed, when reported |
| `session_id` | `str \| None` | The session the call used |
| `session_state` | `str \| None` | `new`, `continued` or `rotated` |
| `retry_after_ms` | `int \| None` | How long the service advises waiting before asking again |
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

| Class | When |
| --- | --- |
| `ValidationError` | A `fetch` argument was rejected locally; nothing was sent |
| `ConfigurationError` | A key is missing, or a client option is invalid (see [Configuration](#configuration)) |
| `APIConnectionError` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read |
| `APITimeoutError` | The call's timeout passed (a subclass of `APIConnectionError`) |
| `APIUnavailableError` | No router node was usable; `__cause__` is the last node's error, if any (a subclass of `APIConnectionError`) |
| `OutcomeError` | Raised by `page.raise_for_outcome()`; `err.page` is the page. Base of the two below |
| `AbsentError` | The target says the page does not exist |
| `RefusedError` | Any other outcome than `delivered` or `absent` |
| `APIError` | The service answered with an error. Base of the classes below |
| `BadRequestError` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried |
| `AuthenticationError` | 401: the key is unknown or revoked |
| `InsufficientCreditsError` | 402 `credits_exhausted`: no credits left |
| `LimitReachedError` | Any other 402: the key's or agent's monthly credit limit is reached |
| `PermissionDeniedError` | 403: the key may not do this |
| `RateLimitError` | 429: too many requests |
| `TargetUnreachedError` | 502 `target_unreached`: the target could not be reached |
| `ServerError` | Any other 5xx |

An `APIError` carries `status`, `code` (a stable machine-readable string, `"unknown"` when none was sent),
`message`, `request_id` and `retry_after_ms`. Error messages never contain your keys.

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
- no usable router node (`APIUnavailableError`), as its last node's error would be, and for any method when no
  node was tried;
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

- **`timeout`** (default 95 seconds) is for `fetch`. It must be at least 90 seconds, because the service may
  spend up to 85 seconds on one request. Set it on the client or per call.
- **`billing_timeout`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of seconds. `timeout` never changes it.

A call that runs out of time raises `APITimeoutError`. Within that time, a `fetch` connect has at most 5 seconds
and its TLS handshake another 5 seconds; one that is not done by then raises `APIConnectionError`. The async client enforces the deadline exactly. The
sync client checks it between steps and between body chunks, so a body that stalls after some chunks can
overrun by the time those chunks took.

```python
from doublecrawl import DoubleCrawl

with DoubleCrawl(timeout=180, billing_timeout=10) as client:
    page = client.fetch("https://example.com/", timeout=240)
```

## Sessions

Calls with the same `session_id` leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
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

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. `fetch` connects to them by address
itself, instead of leaving the choice to the system's resolver:

- **Finding them.** The first call reads the hostname's IPv4 addresses through the system resolver (the hosts
  file included), waiting at most 5 seconds; after that the SDK asks a node for the current list every 30
  seconds, every 5 seconds while a node is left out or a call waits. A call starts the refresh (on a
  background thread, or an asyncio task for `AsyncDoubleCrawl`) and does not wait for it. An address leaves
  the list after three answers without it. While no address is known, calls go by hostname.
- **Sessions.** Calls with the same `session_id` go to the same node while it is usable; calls without one are
  spread at random. A session also works on another node, so a move is not an error; the same node only lets the
  service reuse what it holds for the session.
- **Failures.** A node whose connection is refused or not made within 5 seconds, or whose TLS handshake fails
  or does not finish within another 5 seconds, is left out for 5 seconds, then 10, 20 and 60 while it keeps
  failing, and the call moves on to the next node with the same request id: the first node never saw it. A
  connection that drops after the request was sent, or a call that runs out of time, is not moved to another
  node, because the node may have acted on it; it goes through the [retry rules](#retries). A move needs at
  least 90 seconds of the call's timeout left: after a connect that took the full 5 seconds, the default
  95-second timeout leaves less, and the call raises `APIUnavailableError`; a `timeout` of 100 leaves room to
  move on.
- **No usable node.** The call waits for one, at most 10 seconds and never so long that less than 90 seconds of
  its timeout would be left (with the default 95-second timeout, about 5 seconds), then raises
  `APIUnavailableError`, whose `__cause__` is the last node's error.

The certificate is always checked against the base URL's host (its IP address when the base URL has one),
never against a node's address, and `Host` is that host. The list of nodes, their health and the waiting calls
belong to one client: create one client and reuse it. A `DoubleCrawl` client is safe to share between threads.

Routing applies when `base_url` is `https` with a hostname (not an IP address or `localhost`). Calls go by
hostname instead when the HTTP client sends through a proxy (`proxy=`, `mounts=`, or `HTTPS_PROXY`/`ALL_PROXY`
read from the environment with `trust_env`; also for hosts that `NO_PROXY` excludes) or through a transport
other than httpx's own (`httpx.MockTransport` included). An `http_client` shared by clients with different
base URLs routes for the first of them only; the others go by hostname. The `nodes` option overrides the
default:

```python
from doublecrawl import DoubleCrawl

# Only these nodes, never refreshed; also with an http:// base_url.
pinned = DoubleCrawl(nodes=["192.0.2.10", "192.0.2.11"])
# By hostname, as without routing.
plain = DoubleCrawl(nodes=[])
```

A proxy wins over `nodes`. Billing calls always go by hostname.

## Billing

`client.billing` reads the account of the billing key. Results are frozen pydantic models with snake_case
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

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
