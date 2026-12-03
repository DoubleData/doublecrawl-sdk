<div align="center">

# DoubleCrawl for Ruby

[![Gem](https://img.shields.io/gem/v/doublecrawl?color=2f6feb)](https://rubygems.org/gems/doublecrawl)
[![Ruby](https://img.shields.io/badge/ruby-%E2%89%A5%203.0-555)](https://rubygems.org/gems/doublecrawl)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
gem install doublecrawl
```

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new # reads DOUBLECRAWL_API_KEY
page = client.fetch("https://example.com/")
puts "#{page.status} #{page.outcome}" # => 200 delivered
puts page.text[0, 80]
```

The official Ruby SDK for DoubleCrawl, the API that fetches web pages for you, built on the standard library
alone: no runtime dependencies.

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

## Install

Run `gem install doublecrawl` or, with Bundler, add `gem "doublecrawl"` to your `Gemfile`. Needs Ruby 3.0 or
newer.

You need two keys from the [console](https://app.doublecrawl.com): an **API key** (`ddr_…`) to fetch pages and,
if you read credits, usage or invoices from code, a **Billing API key** (`dcb_…`), called the billing key below.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new

# Fetch a page. You get the target's answer whatever its status.
page = client.fetch("https://example.com/")
puts "#{page.status} #{page.outcome} #{page.request_id}" # => 200 delivered 3f1c…
puts page.text[0, 80]

# Send a POST with headers and a body.
echo = client.fetch("https://httpbin.org/anything", method: "POST",
  headers: {"Content-Type" => "application/json"}, body: '{"hello": "world"}')
puts echo.json["json"]["hello"] # => world

# See your credits.
balance = client.billing.balance
puts "#{balance.total} credits left"
```

## Configuration

`DoubleCrawl::Client.new` takes these keyword arguments. Everything is optional.

| Option | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `api_key:` | `DOUBLECRAWL_API_KEY` | | Key for `fetch` |
| `billing_key:` | `DOUBLECRAWL_BILLING_KEY` | | Key for `billing.*` |
| `base_url:` | | `"https://api.doublecrawl.com"` | Endpoint `fetch` sends requests to |
| `billing_base_url:` | | `"https://app.doublecrawl.com/api/v1"` | Endpoint of the Billing API |
| `timeout:` | | `95` | Seconds a whole `fetch` may take, retries included; at least `90` |
| `billing_timeout:` | | `30` | Seconds a whole billing call may take, retries included; any finite positive number |
| `max_retries:` | | `1` | How many times a failed call may be retried |
| `nodes:` | | | IPv4 addresses of the router nodes `fetch` uses instead of finding them; `[]` sends by hostname. See [Router nodes](#router-nodes) |

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new(
  api_key: ENV["MY_DOUBLECRAWL_KEY"], # nil falls back to DOUBLECRAWL_API_KEY
  max_retries: 2
)
```

An option wins over its environment variable; an empty or blank string counts as not set. A missing key is
not an error when you build the client: the first call that needs it raises `DoubleCrawl::ConfigurationError`,
so a fetch-only program needs no billing key.

The other options are checked when you build the client: `Client.new` raises `ConfigurationError` when
`base_url:` or `billing_base_url:` is not an absolute `http://` or `https://` URL with a host and, if given, a
port from 1 to 65535 (ASCII only, valid percent-escapes, no query or fragment), `timeout:` is not a finite
number of at least 90, `billing_timeout:` is not a finite number above 0, `max_retries:` is not an `Integer`
of 0 or more, `nodes:` is not an `Array` of IPv4 addresses, or a key contains whitespace or control
characters. Whitespace around a key is dropped first, so a key read from a file with a trailing newline works.

A client can be shared across threads. The router-node state of a client (see [Router nodes](#router-nodes)) is
guarded by a lock. Connections stay open after a call and are reused, by one call at a time, for later calls to
the same router node and base URL: at most 8 idle ones each, none idle for more than 4 seconds, well under the
router's 2-minute idle timeout. All clients in a process share them; a forked child starts without any. There is
no method to close them: an expired one is closed by the next call, any left over by the router. A request that
fails on a reused connection is not sent again on its own; the [retry rules](#retries) apply as to any other.

## Fetching pages

```text
client.fetch(url, method: "GET", headers: {}, body: nil, country: nil, session_id: nil,
             redirect: nil, request_id: nil, timeout: nil) -> DoubleCrawl::Page
```

`url` must be an absolute `http://` or `https://` URL with a host and, if given, a port from 1 to 65535,
without whitespace or control characters. It is sent exactly as you give it, so non-ASCII paths and hosts such
as `https://example.com/żółw` and stray percent signs such as `https://example.com/50%-off` pass through
unchanged. The other arguments are keywords:

| Argument | Type | Default | Purpose |
| --- | --- | --- | --- |
| `method:` | `String` | `"GET"` | HTTP method for the target, sent upper-cased; empty means `GET` |
| `headers:` | `Hash` | `{}` | Headers for the target, name to a `String` or an `Array` of them; an array sends the header once per item, in order. The order of the names is sent too; only the first 64 names are sent as the order (the service's limit), and the service places the rest after them |
| `body:` | `String` | `nil` | Body for the target; a binary (`ASCII-8BIT`) string is sent as its bytes, any other as UTF-8 |
| `country:` | `String` | `nil` | Two-letter country code to fetch from, such as `"DE"` (see below) |
| `session_id:` | `String` | `nil` | Send calls from one exit address, see [Sessions](#sessions) |
| `redirect:` | `"follow"` or `"manual"` | `nil` (follows redirects) | `"manual"` returns a redirect as the page instead of following it |
| `request_id:` | `String` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `timeout:` | `Numeric` | the client's | Seconds this call may take, at least `90` |

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new

# A header with two values, sent in order
client.fetch("https://httpbin.org/headers", headers: {"Accept" => ["text/html", "application/json"]})
```

**Country.** `country:` is sent with the request (lower-cased); it takes effect when the service honours it.
Check the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header, so pages normally arrive uncompressed. If you
set one and the target answers with `gzip` or `deflate`, the body is decoded for you and `Content-Encoding` and
`Content-Length` are removed from `page.headers`. Other encodings (`br`, `zstd`), bodies that fail to decode,
and bodies that would decode to more than 16 MiB are left as sent and keep their `Content-Encoding`.

Arguments are checked before anything is sent: a bad URL, header name, session id, request id, country,
redirect mode or timeout, or an argument of the wrong type, raises `DoubleCrawl::ValidationError` and nothing is sent.

## The `Page`

`fetch` returns a `DoubleCrawl::Page` for every answer from the target, a 404 or a 500 included. The target's
status and the service's verdict are separate:

| Reader | Type | Meaning |
| --- | --- | --- |
| `status` | `Integer` | HTTP status the target answered with |
| `headers` | `DoubleCrawl::Headers` | The target's headers plus the service's `X-DD-*` headers, case-insensitive: `headers["content-type"]` joins repeated values with `", "`, `headers.get_fields("set-cookie")` keeps them apart, `headers.to_h` gives lower-cased name to values |
| `body` | `String` | The exact bytes of the body (binary, frozen) |
| `text` | `String` | The body as UTF-8; invalid bytes become `U+FFFD` instead of raising |
| `json` | `Object` | The body parsed as JSON; raises `JSON::ParserError` when it is not JSON |
| `outcome` | `String` or `nil` | The service's verdict as sent: `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `request_id` | `String` or `nil` | Id of the call, to look it up in the console |
| `final_url` | `String` or `nil` | URL the page came from after redirects, when reported |
| `redirects` | `Integer` or `nil` | How many redirects were followed, when reported |
| `session_id` | `String` or `nil` | The session the call used |
| `session_state` | `String` or `nil` | `new`, `continued` or `rotated` |
| `retry_after_ms` | `Integer` or `nil` | How long the service advises waiting before asking again |
| `raise_for_outcome` | `Page` | Returns the page when `delivered`; raises `AbsentError` for `absent`, `RefusedError` otherwise |

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new
begin
  page = client.fetch("https://example.com/doublecrawl-sdk-missing").raise_for_outcome
  puts page.text
rescue DoubleCrawl::AbsentError => e
  puts "no such page: #{e.page.status}" # => no such page: 404
end
```

## Errors

Every error the SDK raises is a `DoubleCrawl::Error`, a `StandardError`; the one exception is `page.json`, which
raises `JSON::ParserError` for a body that is not JSON. All classes live under `DoubleCrawl::`.

| Class | When |
| --- | --- |
| `ValidationError` | An argument of a call was rejected locally; nothing was sent |
| `ConfigurationError` | A key is missing, or a client option is invalid (see [Configuration](#configuration)) |
| `APIConnectionError` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read |
| `APITimeoutError` | The call's timeout passed (a subclass of `APIConnectionError`) |
| `APIUnavailableError` | No router node was usable; `cause` is the last node's error, if any (a subclass of `APIConnectionError`) |
| `AbsentError`, `RefusedError` | Raised by `page.raise_for_outcome`; `e.page` is the page |
| `APIError` | The service answered with an error. Base of the classes below |
| `BadRequestError` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out |
| `AuthenticationError` | 401: the key is unknown or revoked |
| `InsufficientCreditsError` | 402 `credits_exhausted`: no credits left |
| `LimitReachedError` | Any other 402: the key's or agent's monthly credit limit is reached |
| `PermissionDeniedError` | 403: the key may not do this |
| `RateLimitError` | 429: too many requests |
| `TargetUnreachedError` | 502 `target_unreached`: the target could not be reached |
| `ServerError` | Any other 5xx |

An `APIError` carries `status`, `code` (a stable machine-readable string, `"unknown"` when none was sent),
`message`, `request_id` and `retry_after_ms`. Error messages and `inspect` never contain your keys.

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new
begin
  client.fetch("https://example.com/")
rescue DoubleCrawl::InsufficientCreditsError
  puts "top up at https://app.doublecrawl.com"
rescue DoubleCrawl::APIError => e
  puts [e.status, e.code, e.request_id, e.retry_after_ms].inspect
end
```

## Retries

The SDK retries a failed call at most `max_retries:` times (default `1`), only in the cases below.

**`fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection, for any method;
- no usable router node (`APIUnavailableError`), as its last node's error would be, and for any method when no
  node was tried;
- a connection that broke off before the answer or was not made within 5 seconds, a 5xx from something other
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

Set `max_retries: 0` to turn retries off.

## Timeouts

`fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`timeout:`** (default 95 seconds) is for `fetch`. It must be at least 90 seconds, because the service may
  spend up to 85 seconds on one request. Set it on the client or per call.
- **`billing_timeout:`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of seconds. `timeout:` never changes it.

A call that runs out of time raises `DoubleCrawl::APITimeoutError`. Within that time, a `fetch` connect has at most
5 seconds and its TLS handshake another 5 seconds; one that is not done by then raises `APIConnectionError`.

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new(timeout: 180, billing_timeout: 10)
page = client.fetch("https://example.com/", timeout: 240)
```

## Sessions

Calls with the same `session_id:` leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new
first = client.fetch("https://example.com/", session_id: "checkout-42")
second = client.fetch("https://example.com/", session_id: "checkout-42")
puts "#{first.session_state} #{second.session_state}" # => new continued
```

`session_state` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. `fetch` connects to them by address
itself, instead of leaving the choice to the system's resolver:

- **Finding them.** The first call reads the hostname's IPv4 addresses (A records) from DNS, waiting at most 5
  seconds; after that the SDK asks a node for the current list every 30 seconds, every 5 seconds while a node is
  left out or a call waits. A call starts the refresh on a background thread and does not wait for it. An
  address leaves the list after three answers without it. While no address is known, calls go by hostname.
- **Sessions.** Calls with the same `session_id:` go to the same node while it is usable; calls without one are
  spread at random. A session also works on another node, so a move is not an error; the same node only lets the
  service reuse what it holds for the session.
- **Failures.** A node whose connection is refused or not made within 5 seconds, or whose TLS handshake fails
  or does not finish within another 5 seconds, is left out for 5 seconds, then 10, 20 and 60 while it keeps
  failing, and the call moves on to the next node with the same request id: the first node never saw it. A
  connection that drops after the request was sent, or a call that runs out of time, is not moved to another
  node, because the node may have acted on it; it goes through the [retry rules](#retries). A move needs at least
  90 seconds of the call's timeout left: after a connect that took the full 5 seconds, the default 95-second
  timeout leaves less, and the call raises `APIUnavailableError`; a `timeout:` of 100 leaves room to move on.
- **No usable node.** The call waits for one, at most 10 seconds and never so long that less than 90 seconds of
  its timeout would be left (with the default 95-second timeout, about 5 seconds), then raises
  `APIUnavailableError`, whose `cause` is the last node's error.

The certificate is always checked against the base URL's host (its IP address when the base URL has one), never
against a node's address, and `Host` is that host. The list of nodes, their health and the waiting calls belong
to one client: create one client and reuse it.

Routing applies when `base_url:` is `https` with a hostname (not an IP address or `localhost`). Calls go by
hostname instead when `Net::HTTP` would send them through a proxy from the environment: `http_proxy`, which
`Net::HTTP` reads for `https` URLs too, unless `no_proxy` excludes the host. The `nodes:` option overrides the
default:

```ruby
require "doublecrawl"

# Only these nodes, never refreshed; also with an http:// base_url.
pinned = DoubleCrawl::Client.new(nodes: ["192.0.2.10", "192.0.2.11"])
# By hostname, as without routing.
plain = DoubleCrawl::Client.new(nodes: [])
```

A proxy wins over `nodes:`. Billing calls always go by hostname.

## Billing

`client.billing` reads the account of the billing key. Results are frozen `Struct`s with snake_case
readers. Credits are `Integer`s, timestamps are `Time`s in UTC, and days are `Date`s (UTC days).

| Method | Returns |
| --- | --- |
| `balance` | `Balance`: `total` and `lots`, each a `Lot` (`id, source, amount, remaining, expires_at, created_at`) |
| `usage(from: nil, to: nil, by_day: false)` | `Usage`: `from`, `to`, `by`, `items` (`UsageItem`: `key_id, agent_id, name, day, requests, credits`) and `totals` (`UsageTotals`: `requests, credits`) |
| `invoices(cursor: nil)` | `InvoicePage`: `items` (`Invoice`: `id, date, number, description, amount_cents, status, pdf_url, hosted_url`) and `next_cursor` |
| `keys` | `Array<Key>`: `id, name, owner, status, created_at, last_used_at`; the key itself is never returned |
| `agents` | `Array<Agent>`: `id, name, client, owner, status, created_at, last_used_at` |

`usage` reports one item per key or agent, or per key or agent and day with `by_day: true`. `from:` and `to:`
take a `Date` or a `Time` (anything else raises `ValidationError`); a `Time` counts by the day in its own zone,
so pass a `Date` or a UTC `Time` for a UTC day. `from:` is inclusive and **`to:` is exclusive**.
Without them the service reports the last 30 days, today included.

```ruby
require "date"
require "doublecrawl"

client = DoubleCrawl::Client.new

# Credits spent per day in November 2026
usage = client.billing.usage(from: Date.new(2026, 11, 1), to: Date.new(2026, 12, 1), by_day: true)
usage.items.each { |item| puts "#{item.day} #{item.name} #{item.credits}" }
puts "total #{usage.totals.credits}"

# Every invoice, page by page
cursor = nil
loop do
  invoices = client.billing.invoices(cursor: cursor)
  invoices.items.each { |invoice| puts "#{invoice.date.to_date} #{invoice.amount_cents} #{invoice.status}" }
  cursor = invoices.next_cursor
  break unless cursor
end
```

Billing errors map to the same classes as above (a bad billing key is an `AuthenticationError`); they carry no
request id.

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
