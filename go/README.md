<div align="center">

# DoubleCrawl for Go

[![Go Reference](https://pkg.go.dev/badge/github.com/doubledata/doublecrawl-sdk/go.svg)](https://pkg.go.dev/github.com/doubledata/doublecrawl-sdk/go)
[![Go](https://img.shields.io/badge/go-1.23%2B-555)](https://go.dev/dl/)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

```sh
go get github.com/doubledata/doublecrawl-sdk/go
```

```go
package main

import (
	"context"
	"fmt"
	"log"

	doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
)

func main() {
	client, err := doublecrawl.New() // reads DOUBLECRAWL_API_KEY
	if err != nil {
		log.Fatal(err)
	}
	page, err := client.Fetch(context.Background(), "https://example.com/", nil)
	if err != nil {
		log.Fatal(err)
	}
	text := page.Text()
	fmt.Println(page.Status, page.Outcome, text[:min(80, len(text))])
}
```

The official Go SDK for DoubleCrawl, the API that fetches web pages for you: typed, context-aware, standard
library only.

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
go get github.com/doubledata/doublecrawl-sdk/go
```

Needs Go 1.23 or newer and has no dependencies outside the standard library. The package name is
`doublecrawl`:

```go
import doublecrawl "github.com/doubledata/doublecrawl-sdk/go"
```

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```go
ctx := context.Background()
client, err := doublecrawl.New() // reads DOUBLECRAWL_API_KEY and DOUBLECRAWL_BILLING_KEY
if err != nil {
	log.Fatal(err)
}

// Fetch a page. Any answer from the target is a Page, whatever its status.
page, err := client.Fetch(ctx, "https://example.com/", nil)
if err != nil {
	log.Fatal(err)
}
fmt.Println(page.Status, page.Outcome, page.RequestID)

// Send a POST with headers and a body.
echo, err := client.Fetch(ctx, "https://httpbin.org/anything", &doublecrawl.FetchOptions{
	Method: "POST",
	Header: http.Header{"Content-Type": {"application/json"}},
	Body:   []byte(`{"hello":"world"}`),
})
if err != nil {
	log.Fatal(err)
}
var reply struct {
	JSON map[string]string `json:"json"`
}
if err := echo.JSON(&reply); err != nil {
	log.Fatal(err)
}
fmt.Println(reply.JSON["hello"])

// See your credits.
balance, err := client.Billing().Balance(ctx)
if err != nil {
	log.Fatal(err)
}
fmt.Println(balance.Total, "credits left")
```

The longer samples in this README are compiled examples in the package ([`example_test.go`](example_test.go)),
also shown on [pkg.go.dev](https://pkg.go.dev/github.com/doubledata/doublecrawl-sdk/go).

## Configuration

`doublecrawl.New(opts ...Option)` takes these options. Every one is optional. A `*Client` is safe for
concurrent use; create one and share it.

| Option | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `WithAPIKey(key)` | `DOUBLECRAWL_API_KEY` | | Key for `Fetch` |
| `WithBillingKey(key)` | `DOUBLECRAWL_BILLING_KEY` | | Key for `Billing()` calls |
| `WithBaseURL(url)` | | `https://api.doublecrawl.com` | Endpoint `Fetch` sends requests to |
| `WithBillingBaseURL(url)` | | `https://app.doublecrawl.com/api/v1` | Endpoint of the Billing API |
| `WithTimeout(d)` | | `95 * time.Second` | Timeout of a whole `Fetch`, retries included; at least 90 s |
| `WithBillingTimeout(d)` | | `30 * time.Second` | Timeout of a whole billing call, retries included; any positive duration |
| `WithMaxRetries(n)` | | `1` | How many times a failed call may be retried; `0` turns retries off |
| `WithHTTPClient(hc)` | | a plain `*http.Client` | HTTP client for every call, for your own transport, proxy or TLS settings |
| `WithNodes(ips...)` | | | `WithNodes()` sends every `Fetch` by hostname. See [Connections](#connections) |

An option wins over its environment variable. Keys are used without surrounding whitespace, and an empty key
counts as not given. A missing key is not an error when you create the client: the first call that needs it
returns a `KindConfiguration` error, so a fetch-only program needs no billing key. `New` returns a
`KindConfiguration` error for an invalid option: a base URL that is not an absolute `http` or `https` URL or
that has a query or fragment, a timeout under 90 s, a billing timeout that is not positive, a negative retry
count, a key with a control character (the error never shows the key), or a `WithNodes` address that is not an
IPv4 address such as `"192.0.2.1"`.

With `WithHTTPClient`, the SDK never follows redirects from the service, whatever the `CheckRedirect` of your
client says (a redirect from the target is part of the page), and ignores the client's `Timeout`:
`WithTimeout`, `WithBillingTimeout` and `ctx` bound every call.

## Fetching pages

```go
page, err := client.Fetch(ctx, url, opts) // opts is a *doublecrawl.FetchOptions, or nil for a plain GET
```

`url` must start with `http://` or `https://`, name a host (with a port of 1 to 65535, if any), and contain
no spaces or control characters. Nothing else in it is checked, and it is sent exactly as you give it, so
non-ASCII characters and stray `%` signs pass. The fields of `FetchOptions`, all optional:

| Field | Type | Default | Purpose |
| --- | --- | --- | --- |
| `Method` | `string` | `"GET"` | HTTP method for the target, sent upper-cased |
| `Header` | `http.Header` | none | Headers for the target; every value of a name is sent, in order |
| `HeaderOrder` | `[]string` | none | Header names in the order to send them, each once, at most 64; without it the service sorts your application headers by name |
| `Body` | `[]byte` | none | Body for the target, sent byte for byte |
| `Country` | `string` | none | Two-letter country code to fetch from, such as `"DE"` (see below) |
| `SessionID` | `string` | none | Send calls from one exit address, see [Sessions](#sessions) |
| `Redirect` | `string` | `"follow"` | `"manual"` returns a redirect as the page instead of following it |
| `Format` | `string` | `"raw"` | `"markdown"` turns an HTML page into Markdown, see [Markdown](#markdown) |
| `Content` | `string` | `"full"` | `"main"` keeps only the page's main content; needs `Format: "markdown"` |
| `RequestID` | `string` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `Timeout` | `time.Duration` | client's | Timeout of this call, at least 90 s |

```go
page, err := client.Fetch(ctx, "https://httpbin.org/headers", &doublecrawl.FetchOptions{
	// Two Accept headers, sent in this order.
	Header:  http.Header{"Accept": {"text/html", "application/json"}},
	Country: "DE",
	Timeout: 3 * time.Minute,
})
```

**Country.** `Country` is sent with the request (lower-cased) and takes effect when the service honours it.
Check the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header for the target, so pages normally arrive
uncompressed. If you set one and the target answers with `gzip` or `deflate`, the body is decoded for you and
`Content-Encoding` and `Content-Length` are removed from `page.Header`. Other encodings (`br`, `zstd`), bodies
that fail to decode, and bodies that would decode to more than 16 MiB are left as sent and keep their
`Content-Encoding`.

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode, format,
content or timeout returns a `KindValidation` error and nothing is sent. So does `Content: "main"` without
`Format: "markdown"`.

### Markdown

Set `Format: "markdown"` to get an HTML page as Markdown. It costs the same as a raw fetch. Asking for it never
fails the request: what is not HTML (JSON, a PDF, an image) or cannot be converted comes back as the website sent
it. Check `page.Format` before reading the body as Markdown.

```go
page, err := client.Fetch(ctx, "https://example.com/", &doublecrawl.FetchOptions{Format: "markdown", Content: "main"})
if err != nil {
	log.Fatal(err)
}
if page.Format == "markdown" {
	fmt.Println(page.Text())
} else {
	fmt.Println("kept as sent:", page.FormatReason) // such as not_html
}
```

The Markdown starts with front matter (title, description, image) and ends with the page's JSON-LD in one
` ```json ` block, which can hold several JSON values one after another. `Content: "main"` leaves out what the
page marks up as menu, header, footer and asides. If that cut something you need, such as a next-page link, fetch
again with `Content: "full"`: a new, billed request. With `main`, `page.Header` holds `X-DD-Format-Content`
(`main` when something was cut, `full` when nothing was) and `X-DD-Format-Full-Bytes` (the size of the full
page's Markdown). Data in attributes and scripts is not in the Markdown: use raw for that. The Markdown is the
website's content: treat it as untrusted.

## The `Page`

`Fetch` returns a `*Page` for every answer from the target, a 404 or a 500 included. The target's status and
the service's verdict are separate:

| Field or method | Type | Meaning |
| --- | --- | --- |
| `Status` | `int` | HTTP status the target answered with |
| `Header` | `http.Header` | The target's headers plus the service's `X-DD-*` headers; `Header.Values("Set-Cookie")` keeps cookies apart |
| `Body` | `[]byte` | The exact bytes of the body |
| `Text()` | `string` | The body as UTF-8; each invalid byte becomes `U+FFFD` |
| `JSON(v any)` | `error` | Decodes the body as JSON into `v`; unknown fields are ignored |
| `Outcome` | `string` | The service's verdict, one of the `Outcome…` constants: `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `RequestID` | `string` | Id of the call, to look it up in the console |
| `FinalURL` | `string` | URL the page came from after redirects; empty when not reported |
| `Redirects` | `*int` | How many redirects were followed; `nil` when not reported |
| `SessionID` | `string` | The session the call used; empty without one |
| `SessionState` | `string` | `new`, `continued` or `rotated` (`SessionNew`, `SessionContinued`, `SessionRotated`); empty without a session |
| `Format` | `string` | `markdown` when the body was converted, `raw` when it is as the website sent it; empty unless `Format: "markdown"` was asked for |
| `FormatReason` | `string` | Why the body stayed `raw`, such as `not_html`, `status`, `empty` or `too_large`; new values may appear |
| `RetryAfter` | `*time.Duration` | How long the service advises waiting before asking again; `nil` when it gave no advice |
| `CheckOutcome()` | `error` | `nil` when `delivered`; else an `*Error` of kind `KindAbsent` or `KindRefused` carrying the page |

```go
page, err := client.Fetch(ctx, "https://example.com/doublecrawl-sdk-missing", nil)
if err != nil {
	log.Fatal(err)
}
if err := page.CheckOutcome(); errors.Is(err, doublecrawl.ErrAbsent) {
	fmt.Println("no such page:", page.Status) // no such page: 404
} else if err != nil {
	log.Fatal(err)
}
```

## Errors

Every error the SDK returns is a `*doublecrawl.Error`. Match it with `errors.Is` against a sentinel, or read
its `Kind` after `errors.As`:

| Kind | Sentinel | When | What to do |
| --- | --- | --- | --- |
| `KindValidation` | `ErrValidation` | An argument of a call was rejected locally; nothing was sent | Fix the argument the message names |
| `KindConfiguration` | `ErrConfiguration` | A key is missing (returned by the call that needs it), or a client option is invalid (returned by `New`), `WithNodes` included | Fix the option, or set the key the message names |
| `KindConnection` | `ErrConnection` | The service could not be reached, something other than the service answered (`Status` is set then), or the Billing API answered with a body the SDK cannot read | Check connectivity to `api.doublecrawl.com`, retry later |
| `KindTimeout` | `ErrTimeout` | The call's timeout passed; also matches `ErrConnection` | Retry later; the request may have finished, so check the console's request logs first |
| `KindUnavailable` | `ErrUnavailable` | No API server could be reached; `errors.Unwrap` gives the last connection error, if any; also matches `ErrConnection` | Check connectivity to `api.doublecrawl.com`, retry later |
| `KindAbsent`, `KindRefused` | `ErrAbsent`, `ErrRefused` | Returned by `page.CheckOutcome()`; `Page` is the page | The target's answer: the page is on the error |
| `KindBadRequest` | `ErrBadRequest` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out | Fix the request; the message says what is wrong |
| `KindAuthentication` | `ErrAuthentication` | 401: the key is unknown or revoked | Check the key, or create one at https://app.doublecrawl.com/keys |
| `KindInsufficientCredits` | `ErrInsufficientCredits` | 402 `credits_exhausted`: no credits left | Top up at https://app.doublecrawl.com |
| `KindLimitReached` | `ErrLimitReached` | Any other 402: the key's or agent's monthly credit limit is reached | Raise the key's or agent's monthly limit in the console, or wait for next month |
| `KindPermissionDenied` | `ErrPermissionDenied` | Any other 403: the key may not do this, or the workspace is suspended | Use a key that may do this |
| `KindTargetBlocked` | `ErrTargetBlocked` | 403 `target_blocked`, from older routers (newer routers pace these domains, see 429 `target_rate_limited`): the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. If the URL redirected to a restricted domain, the fetch is billed and its content withheld. Also matches `ErrPermissionDenied` | Don't retry: fetch another site |
| `KindRateLimit` | `ErrRateLimit` | 429 `concurrency_limit_reached`: too many requests at once for the workspace or the key. 429 `target_rate_limited`: the target's domain is paced (government sites, 2 requests per second per domain across all DoubleCrawl users) and no slot came free in time; not fetched, not billed | `concurrency_limit_reached`: wait `RetryAfter` (1 s) or send fewer at once. `target_rate_limited`: retry after `RetryAfter` (the domain is paced for every DoubleCrawl user, so sending fewer does not help). Fetch never retries either |
| `KindTargetUnreached` | `ErrTargetUnreached` | 502 `target_unreached`: the target could not be reached | Wait `RetryAfter`, then try again |
| `KindServer` | `ErrServer` | Any other 5xx | Retry later; report the request id if it persists |
| `KindAPI` | `ErrAPI` | Any other error status. `ErrAPI` also matches every kind from `KindBadRequest` to `KindServer`, `KindTargetBlocked` included | Read the code and message; report the request id if it persists |

An `*Error` carries `Status`, `Code` (a stable machine-readable string, `"unknown"` when none was sent),
`Message`, `RequestID` and `RetryAfter`, a `*time.Duration` (`nil` when the service gave no advice). For
connection and timeout errors, `errors.Unwrap` gives the transport error. `Error()` is the message followed by the
status, code and request id, such as `doublecrawl: no credits left (status 402, code credits_exhausted, request id
3f1c…)`. Error messages never contain your keys.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with a
`KindTargetUnreached` error (`502 target_unreached`): there is no page. A returned page whose `Outcome` is anything
other than `delivered` or `absent` (`refused`, `request_error`, `unreached` or a newer value) makes
`CheckOutcome()` fail with a `KindRefused` error.

```go
_, err = client.Fetch(ctx, "https://example.com/", nil)
var e *doublecrawl.Error
switch {
case err == nil:
	fmt.Println("fetched")
case errors.Is(err, doublecrawl.ErrInsufficientCredits):
	fmt.Println("top up at https://app.doublecrawl.com")
case errors.Is(err, doublecrawl.ErrAPI) && errors.As(err, &e):
	fmt.Println(e.Status, e.Code, e.RequestID)
	if e.RetryAfter != nil {
		fmt.Println("the service advises asking again in", *e.RetryAfter)
	}
default:
	log.Fatal(err)
}
```

## Retries

The SDK retries a failed call at most `WithMaxRetries` times (default `1`), only in the cases below.

**`Fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection, for any method;
- no reachable API server (`KindUnavailable`) when the last connection error would be retried by these rules, or
  when none was tried;
- a connection that broke off or gave no answer, a 5xx from something other than the service, or a `500`
  from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target.

A setup error (a certificate the client rejects, or a server that does not speak TLS on an `https` base URL)
is never retried, also when it made every API server unusable and the call returns `KindUnavailable` with it
under `errors.Unwrap`. A retry carries the request id with `.r1`, `.r2`… appended. Everything else is returned
as is, with `RetryAfter` set when the service advises a wait, so you decide when to ask again. Advice that is
negative, not a whole number, or too large is ignored, as if none were given.

**Billing calls** retry `429` and `503`, waiting the `Retry-After` the service sends (at most 30 seconds), or
else 1 s, 2 s, 4 s and so on, never more than 30 s per wait. When the wait would run past the call's timeout,
the call does not wait: it returns the `KindRateLimit` or `KindServer` error with its `RetryAfter`.

Use `WithMaxRetries(0)` to turn retries off.

## Timeouts and cancellation

`Fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`WithTimeout`** (default 95 seconds) is for `Fetch`, at least 90 seconds. Set it on the client, or per call
  with `FetchOptions.Timeout`.
- **`WithBillingTimeout`** (default 30 seconds) is for `Billing()` calls. It is set on the client only and can
  be any positive duration. `WithTimeout` never changes it.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds.

Every call also honours its `ctx`: whichever of the context and the timeout ends first ends the call, so use
`ctx` to stop waiting sooner. A request the service already started is still charged. A call that runs out of
time returns a `KindTimeout` error. When you cancel `ctx`, during a request or a wait between retries, the call
returns a `KindConnection` error for which `errors.Is(err, context.Canceled)` is true.

```go
ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
defer cancel()
page, err := client.Fetch(ctx, "https://example.com/", nil)
```

## Sessions

Calls with the same `SessionID` leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```go
opts := &doublecrawl.FetchOptions{SessionID: "checkout-42"}
first, err := client.Fetch(ctx, "https://example.com/", opts)
if err != nil {
	log.Fatal(err)
}
second, err := client.Fetch(ctx, "https://example.com/", opts)
if err != nil {
	log.Fatal(err)
}
fmt.Println(first.SessionState, second.SessionState) // new continued
```

`SessionState` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Connections

`Fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a call
needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error). Create one
`*Client` and share it: it remembers which servers answer and reuses its connections.

Use `WithNodes()` to send every call by hostname, for a proxy or a custom TLS setup. Calls also go by hostname
when the client's transport sends the base URL through a proxy (its `Proxy` function, by default
`http.ProxyFromEnvironment`), or when `WithHTTPClient` gives a client whose `Transport` is not an
`*http.Transport` or dials TLS itself (`DialTLSContext`). An `*http.Transport` of yours keeps your dialer,
settings and TLS configuration. Billing calls always go by hostname.

```go
plain, err := doublecrawl.New(doublecrawl.WithNodes())
```

When no server can be reached, `Fetch` returns a `KindUnavailable` error; `errors.Unwrap` gives the last
connection error.

## Billing

`client.Billing()` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Credits are `int64`, timestamps are `time.Time`
(`*time.Time` when they may be absent), and days are `time.Time` values at midnight UTC.

| Method | Returns |
| --- | --- |
| `Balance(ctx)` | `*Balance`: `Total` and `Lots`, each `{ID, Source, Amount, Remaining, ExpiresAt, CreatedAt}` |
| `Usage(ctx, *UsageOptions)` | `*Usage`: `From`, `To`, `By`, `Items` (`{KeyID, AgentID, Name, Day, Requests, Credits}`) and `Totals` |
| `Invoices(ctx, cursor)` | `*InvoicePage`: `Items` (`{ID, Date, Number, Description, AmountCents, Status, PDFURL, HostedURL}`) and `NextCursor` |
| `Keys(ctx)` | `[]Key`: `{ID, Name, Owner, Status, CreatedAt, LastUsedAt}`; the key itself is never returned |
| `Agents(ctx)` | `[]Agent`: `{ID, Name, Client, Owner, Status, CreatedAt, LastUsedAt}` |

`Usage` reports one item per key or agent, or per key or agent and day with `ByDay: true`. `From` is the first
day reported and **`To` is exclusive**; the date of each is sent as it reads in its own location. Leave them
zero (or pass `nil` options) and the service reports the last 30 days, today included.

```go
// Credits spent per day in November 2026: To is exclusive.
usage, err := client.Billing().Usage(ctx, &doublecrawl.UsageOptions{
	From:  time.Date(2026, time.November, 1, 0, 0, 0, 0, time.UTC),
	To:    time.Date(2026, time.December, 1, 0, 0, 0, 0, time.UTC),
	ByDay: true,
})
if err != nil {
	log.Fatal(err)
}
for _, item := range usage.Items {
	fmt.Println(item.Day.Format(time.DateOnly), item.Name, item.Credits)
}
fmt.Println("total", usage.Totals.Credits)
```

```go
// Every invoice, page by page.
cursor := ""
for {
	page, err := client.Billing().Invoices(ctx, cursor)
	if err != nil {
		log.Fatal(err)
	}
	for _, invoice := range page.Items {
		fmt.Println(invoice.Date.Format(time.DateOnly), invoice.AmountCents, invoice.Status)
	}
	if page.NextCursor == "" {
		break
	}
	cursor = page.NextCursor
}
```

Billing errors map to the same kinds as above (a bad billing key is `KindAuthentication`); they carry no
request id.

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](LICENSE)
