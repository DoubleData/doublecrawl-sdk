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
  - [Markdown](#markdown)
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts](#timeouts)
- [Sessions](#sessions)
- [Connections](#connections)
- [Billing](#billing)
- [Development](#development)

## Install

Run `gem install doublecrawl` or, with Bundler, add `gem "doublecrawl"` to your `Gemfile`. Needs Ruby 3.0 or
newer.

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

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
| `nodes:` | | | `[]` sends every `fetch` by hostname. See [Connections](#connections) |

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

A client can be shared across threads. Connections stay open after a call and are reused, by one call at a time,
for later calls to the same API server and base URL: at most 8 idle ones each, none idle for more than 4 seconds,
well under the server's idle timeout. All clients in a process share them; a forked child starts without any.
There is no method to close them: an expired one is closed by the next call, any other is closed by the server. A
request that fails on a reused connection is not sent again on its own; the [retry rules](#retries) apply as to
any other.

## Fetching pages

```text
client.fetch(url, method: "GET", headers: {}, body: nil, country: nil, session_id: nil,
             redirect: nil, request_id: nil, timeout: nil, format: nil, content: nil) -> DoubleCrawl::Page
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
| `format:` | `"raw"` or `"markdown"` | `nil` (the page as sent) | `"markdown"` asks for the page as Markdown, see [Markdown](#markdown) |
| `content:` | `"full"` or `"main"` | `nil` (the whole page) | `"main"` leaves out the page's menus, header, footer and asides; needs `format: "markdown"` |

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
redirect mode, format, content (`"main"` without `"markdown"` too) or timeout, or an argument of the wrong type,
raises `DoubleCrawl::ValidationError` and nothing is sent.

### Markdown

`format: "markdown"` asks for the page as Markdown. It costs the same as the raw page. The text starts with
front matter (title, description, image); the page's JSON-LD, if any, follows it in one `json` code block,
which can hold several JSON values one after another. `content: "main"` also leaves out what the page marks up
as menus, header, footer and asides; if that cuts something you need, such as a next-page link, fetch again
without it (a new, billed request).

Asking for Markdown never fails a request: a body that is not HTML (JSON, a PDF, an image) or cannot be
converted comes back as the website sent it. So check `page.format` before reading the body as Markdown;
`page.format_reason` says why it was not converted. Data in attributes and scripts is not in the Markdown:
fetch the raw page for that. The Markdown is the website's content, so treat it as untrusted.

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new
page = client.fetch("https://example.com/", format: "markdown", content: "main")
if page.format == "markdown"
  puts page.text
else
  puts "not converted: #{page.format_reason}" # the body is as the website sent it
end
```

With `content: "main"`, the `X-DD-Format-Content` header is `main` when something was cut and `full` when
nothing was, and `X-DD-Format-Full-Bytes` is the size of the whole page's Markdown: read them from
`page.headers`.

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
| `outcome` | `String` or `nil` | The service's verdict as sent, one of the `Page::OUTCOME_*` constants: `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `request_id` | `String` or `nil` | Id of the call, to look it up in the console |
| `final_url` | `String` or `nil` | URL the page came from after redirects, when reported |
| `redirects` | `Integer` or `nil` | How many redirects were followed, when reported |
| `session_id` | `String` or `nil` | The session the call used |
| `session_state` | `String` or `nil` | `new`, `continued` or `rotated` (`Page::SESSION_*`) |
| `retry_after_ms` | `Integer` or `nil` | How long the service advises waiting before asking again |
| `format` | `String` or `nil` | `markdown` when the body was converted, `raw` when it is as the website sent it, `nil` when Markdown was not asked for; new values may appear. See [Markdown](#markdown) |
| `format_reason` | `String` or `nil` | Why the body is `raw`, such as `not_html`, `too_large` or `busy`; new values may appear |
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

| Class | When | What to do |
| --- | --- | --- |
| `ValidationError` | An argument of a call was rejected locally; nothing was sent | Fix the argument the message names |
| `ConfigurationError` | A key is missing, or a client option is invalid (see [Configuration](#configuration)) | Fix the option, or set the key the message names |
| `APIConnectionError` | The service could not be reached, something other than the service answered (`status` is set then), or the Billing API answered with a body the SDK cannot read | Check connectivity to `api.doublecrawl.com`, retry later |
| `APITimeoutError` | The call's timeout passed (a subclass of `APIConnectionError`) | Retry later; the request may have finished, so check the console's request logs first |
| `APIUnavailableError` | No API server could be reached; `cause` is the last connection error, if any (a subclass of `APIConnectionError`) | Check connectivity to `api.doublecrawl.com`, retry later |
| `AbsentError`, `RefusedError` | Raised by `page.raise_for_outcome`; `e.page` is the page | The target's answer: the page is on the error |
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
`message`, `request_id` and `retry_after_ms`. Its `message` ends with the status, code and request id, such as
`no credits left (status 402, code credits_exhausted, request id 3f1c…)`. Error messages and `inspect` never
contain your keys.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with `TargetUnreachedError`
(`502 target_unreached`): there is no page. A returned page whose `outcome` is anything other than `delivered` or
`absent` (`refused`, `request_error`, `unreached` or a newer value) makes `raise_for_outcome` fail with
`RefusedError`.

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
- no reachable API server (`APIUnavailableError`), as its last connection error would be, and for any method
  when none was tried;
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

- **`timeout:`** (default 95 seconds) is for `fetch`, at least 90 seconds. Set it on the client or per call.
- **`billing_timeout:`** (default 30 seconds) is for `billing.*` calls. It is set on the client only and can be
  any positive number of seconds. `timeout:` never changes it.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds. The Ruby SDK has no way to cancel a
call: it returns when the answer arrives or its timeout passes.

A call that runs out of time raises `DoubleCrawl::APITimeoutError`. Within that time, a `fetch` connect has at most
5 seconds and its TLS handshake another 5 seconds; one that is not done by then raises `APIConnectionError`.

```ruby
require "doublecrawl"

client = DoubleCrawl::Client.new(timeout: 180, billing_timeout: 10)
page = client.fetch("https://example.com/", timeout: 240)
```

## Sessions

Calls with the same `session_id:` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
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

## Connections

`fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a call
needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error). Create one
client and reuse it: it remembers which servers answer (see [Configuration](#configuration) for how connections are
reused).

Pass `nodes: []` to send every call by hostname, for a proxy or a custom TLS setup. Calls also go by hostname
when `Net::HTTP` would send them through a proxy from the environment: `http_proxy`, which `Net::HTTP` reads for
`https` URLs too, unless `no_proxy` excludes the host. Billing calls always go by hostname.

```ruby
require "doublecrawl"

plain = DoubleCrawl::Client.new(nodes: [])
```

When no server can be reached, `fetch` raises `APIUnavailableError`; its `cause` is the last connection error.

## Billing

`client.billing` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Results are frozen `Struct`s with snake_case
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

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
