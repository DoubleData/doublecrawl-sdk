<div align="center">

# DoubleCrawl for Java

[![Maven Central](https://img.shields.io/maven-central/v/com.doublecrawl/doublecrawl?color=2f6feb)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl)
[![Java](https://img.shields.io/badge/java-11%2B-555)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

<!-- x-release-please-start-version -->
```kotlin
implementation("com.doublecrawl:doublecrawl:0.2.0")
```
<!-- x-release-please-end -->

```java
import com.doublecrawl.DoubleCrawl;
import com.doublecrawl.Page;

try (DoubleCrawl client = DoubleCrawl.fromEnv()) { // reads DOUBLECRAWL_API_KEY
    Page page = client.fetch("https://example.com/");
    System.out.println(page.status() + " " + page.outcomeValue()); // 200 delivered
    System.out.println(page.text().substring(0, Math.min(80, page.text().length())));
}
```

The official Java SDK for DoubleCrawl, the API that fetches web pages for you: typed, thread-safe, unchecked
exceptions, built on OkHttp and Jackson.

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
- [License](#license)

## Install

Needs Java 11 or newer. The artifact is `com.doublecrawl:doublecrawl` on Maven Central, with the module name
`com.doublecrawl`. It depends on:

- **OkHttp 4.12** or a newer 4.x, which brings in Okio and the Kotlin standard library;
- **Jackson** (`jackson-databind` and `jackson-datatype-jsr310`), built against 2.17 and tested down to 2.13, so it
  also works where a framework such as Spring Boot 2.7 or 3.x manages an older Jackson 2 version.

Jackson is a runtime dependency only, because no Jackson type appears in the SDK's API. To bind
`page.json(...)` to `JsonNode` or to classes with Jackson annotations, add `jackson-databind` to your own
dependencies.

<!-- x-release-please-start-version -->
Gradle (Kotlin DSL):

```kotlin
dependencies {
    implementation("com.doublecrawl:doublecrawl:0.2.0")
}
```

Gradle (Groovy DSL):

```groovy
dependencies {
    implementation 'com.doublecrawl:doublecrawl:0.2.0'
}
```

Maven:

```xml
<dependency>
  <groupId>com.doublecrawl</groupId>
  <artifactId>doublecrawl</artifactId>
  <version>0.2.0</version>
</dependency>
```
<!-- x-release-please-end -->

You need two keys, both created on the [console's Keys page](https://app.doublecrawl.com/keys): an **API key**
(`ddr_…`) to fetch pages and, if you read credits, usage or invoices from code, a separate **Billing API key**
(`dcb_…`), called the billing key below. The API key cannot read your balance.

## Quickstart

```sh
export DOUBLECRAWL_API_KEY=ddr_...
export DOUBLECRAWL_BILLING_KEY=dcb_...
```

```java
import com.doublecrawl.DoubleCrawl;
import com.doublecrawl.FetchRequest;
import com.doublecrawl.Page;
import com.doublecrawl.model.Balance;
import java.util.Map;

try (DoubleCrawl client = DoubleCrawl.fromEnv()) {
    // Fetch a page. You get the target's answer whatever its status.
    Page page = client.fetch("https://example.com/");
    System.out.println(page.status() + " " + page.outcomeValue() + " " + page.requestId());
    System.out.println(page.text().substring(0, Math.min(80, page.text().length())));

    // Send a POST with headers and a body.
    Page echo =
            client.fetch(
                    FetchRequest.builder("https://httpbin.org/anything")
                            .method("POST")
                            .header("Content-Type", "application/json")
                            .body("{\"hello\":\"world\"}")
                            .build());
    Map<?, ?> json = echo.json(Map.class);
    System.out.println(json.get("json")); // {hello=world}

    // See your credits.
    Balance balance = client.billing().balance();
    System.out.println(balance.total() + " credits left");
}
```

`DoubleCrawl` implements `AutoCloseable`: open it with try-with-resources, or keep one instance for the life of
your application and close it on shutdown. It is thread-safe, so share that one instance between threads. Calls
made after `close()` throw `IllegalStateException`.

## Configuration

`DoubleCrawl.fromEnv()` gives a client with the defaults below. `DoubleCrawl.builder()` lets you set any of them:

```java
try (DoubleCrawl client =
        DoubleCrawl.builder()
                .apiKey("ddr_...")
                .billingKey("dcb_...")
                .timeout(Duration.ofSeconds(180))
                .billingTimeout(Duration.ofSeconds(10))
                .maxRetries(2)
                .build()) {
    client.fetch("https://example.com/");
}
```

| Builder method | Environment variable | Default | Purpose |
| --- | --- | --- | --- |
| `apiKey(String)` | `DOUBLECRAWL_API_KEY` | | Key for `fetch` |
| `billingKey(String)` | `DOUBLECRAWL_BILLING_KEY` | | Key for `billing()` calls |
| `baseUrl(String)` | | `https://api.doublecrawl.com` | Endpoint `fetch` sends requests to |
| `billingBaseUrl(String)` | | `https://app.doublecrawl.com/api/v1` | Endpoint of the Billing API |
| `timeout(Duration)` | | 95 seconds | Timeout of a whole `fetch` call, retries included; 90 seconds to 24 hours |
| `billingTimeout(Duration)` | | 30 seconds | Timeout of a whole billing call, retries included; positive, at most 24 hours |
| `maxRetries(int)` | | `1` | How many times a failed call may be retried |
| `httpClient(OkHttpClient)` | | a new client | OkHttp client to share a connection pool, dispatcher and interceptors with |
| `nodes(List<String>)` | | | An empty list sends every `fetch` by hostname. See [Connections](#connections) |

A key set on the builder wins over its environment variable; an empty or blank key counts as not set, and
surrounding whitespace is trimmed. A missing key is not an error when you build the client: the first call that
needs it throws `ConfigurationException`, so a fetch-only program needs no billing key. An invalid option makes
`build()` throw `ConfigurationException`: a `timeout` under 90 seconds, a `billingTimeout` that is not positive,
either timeout over 24 hours, a negative `maxRetries`, a base URL that fails the URL check below, has a query or
fragment, or that OkHttp cannot use, a key containing characters a header cannot carry, or `nodes` with an entry
that is not an IPv4 address such as `"192.0.2.1"`.

When you pass your own `OkHttpClient`, the SDK builds on it, turns off its redirects, connection retries and read
timeout for its own calls, gives `fetch` a 5-second connect timeout, and leaves it open when the `DoubleCrawl`
client is closed. Its `Dns` finds the API servers; with a proxy on it, `fetch` goes by hostname:

```java
OkHttpClient http = new OkHttpClient();
try (DoubleCrawl client = DoubleCrawl.builder().httpClient(http).build()) {
    client.fetch("https://example.com/");
}
// The SDK does not close a client you pass in.
http.dispatcher().executorService().shutdown();
http.connectionPool().evictAll();
```

## Fetching pages

```java
Page page = client.fetch(url);
Page withOptions = client.fetch(FetchRequest.builder(url) /* options */ .build());
```

`url` must be an absolute `http://` or `https://` URL with a host, a port from 1 to 65535 if it has one, and no
spaces or control characters. Nothing else about it is checked: non-ASCII hosts and paths and any percent sign
are fine, and it is sent exactly as you give it. The options on `FetchRequest.builder(url)`:

| Method | Default | Purpose |
| --- | --- | --- |
| `method(String)` | `GET` | HTTP method for the target, sent upper-cased |
| `header(String, String)` | none | A header for the target. Call it again with the same name to send another value. The order of the names is sent too; only the first 64 names are sent as the order (the service's limit), and the service places the rest after them |
| `body(byte[])`, `body(String)` | none | Body for the target; a `String` is sent as UTF-8 |
| `country(String)` | none | Two-letter country code to fetch from, such as `"DE"` (see below) |
| `sessionId(String)` | none | Send calls from one exit address, see [Sessions](#sessions) |
| `redirect(Redirect)` | `FOLLOW` | `Redirect.MANUAL` returns a redirect as the page instead of following it |
| `requestId(String)` | random | Your id for the call, `[A-Za-z0-9._-]{1,128}` |
| `timeout(Duration)` | client's | Timeout of this call, 90 seconds to 24 hours |
| `format(Format)` | `RAW` | `Format.MARKDOWN` asks for the page as Markdown, see [Markdown](#markdown) |
| `content(Content)` | `FULL` | `Content.MAIN` leaves out the page's menus, header, footer and asides; needs `Format.MARKDOWN` |

```java
// A header with two values, sent in order
client.fetch(
        FetchRequest.builder("https://httpbin.org/headers")
                .header("Accept", "text/html")
                .header("Accept", "application/json")
                .build());
```

**Country.** `country` is sent with the request (lower-cased) and takes effect when the service honours it.
Check the [docs](https://doublecrawl.com/docs/) for the countries on offer.

**Compression.** The SDK never adds an `Accept-Encoding` header to the target's request, so pages normally arrive
uncompressed. (On its own hop to the service it sends `Accept-Encoding: identity`, so the target's encoding
reaches you as relayed.) If you set one and the target answers with `gzip` or `deflate`, the body is decoded for
you and `Content-Encoding` and `Content-Length` are removed from `page.headers()`. Other encodings (`br`,
`zstd`), bodies that fail to decode, and bodies that would decode to more than 16 MiB are left as sent and keep
their `Content-Encoding`.

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode or timeout,
or `Content.MAIN` without `Format.MARKDOWN`, makes `build()` (or `fetch(url)`) throw `ValidationException` and
nothing is sent.

### Markdown

`format(Format.MARKDOWN)` asks for the page as Markdown. It costs the same as the raw page. The text starts with
front matter (title, description, image); the page's JSON-LD, if any, follows it in one `json` code block,
which can hold several JSON values one after another. `content(Content.MAIN)` also leaves out what the page
marks up as menus, header, footer and asides; if that cuts something you need, such as a next-page link, fetch
again without it (a new, billed request).

Asking for Markdown never fails a request: a body that is not HTML (JSON, a PDF, an image) or cannot be
converted comes back as the website sent it. So check `page.format()` before reading the body as Markdown;
`page.formatReason()` says why it was not converted. Data in attributes and scripts is not in the Markdown:
fetch the raw page for that. The Markdown is the website's content, so treat it as untrusted.

```java
Page page =
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .format(Format.MARKDOWN)
                        .content(Content.MAIN)
                        .build());
if ("markdown".equals(page.format().orElse(""))) {
    String markdown = page.text();
} else {
    byte[] raw = page.body(); // as the website sent it; page.formatReason() says why
}
```

With `Content.MAIN`, the `X-DD-Format-Content` header is `main` when something was cut and `full` when nothing
was, and `X-DD-Format-Full-Bytes` is the size of the whole page's Markdown: read them from `page.headers()`.

## The `Page`

`fetch` returns a `Page` for every answer from the target, a 404 or a 500 included. The target's status and the
service's verdict are separate:

| Method | Returns | Meaning |
| --- | --- | --- |
| `status()` | `int` | HTTP status the target answered with |
| `headers()` | `Map<String, List<String>>` | The target's headers plus the service's `X-DD-*` headers; lookup ignores case, each `Set-Cookie` is a separate value |
| `body()` | `byte[]` | The exact bytes of the body |
| `text()` | `String` | The body as UTF-8; invalid bytes become `U+FFFD` instead of throwing |
| `json(Class<T>)` | `T` | The body parsed as JSON with Jackson; unknown fields are ignored |
| `outcome()` | `Outcome` | `DELIVERED`, `ABSENT` (the page does not exist), `REFUSED`, `UNREACHED`, `REQUEST_ERROR`, or `UNKNOWN` (no outcome, or one this version does not know) |
| `outcomeValue()` | `String` | The outcome as the service sent it: `delivered`, `absent` (the page does not exist), or another value such as `refused` or `unreached`; new values may appear, so treat anything else as not delivered |
| `requestId()` | `String` | Id of the call, to look it up in the console |
| `finalUrl()` | `Optional<String>` | URL the page came from after redirects, when reported |
| `redirects()` | `OptionalInt` | How many redirects were followed, when reported |
| `sessionId()` | `Optional<String>` | The session the call used |
| `sessionState()` | `Optional<String>` | `new`, `continued` or `rotated` (`Page.SESSION_NEW`, `SESSION_CONTINUED`, `SESSION_ROTATED`) |
| `retryAfterMs()` | `OptionalLong` | How long the service advises waiting before asking again |
| `format()` | `Optional<String>` | `markdown` when the body was converted, `raw` when it is as the website sent it, empty when Markdown was not asked for; new values may appear. See [Markdown](#markdown) |
| `formatReason()` | `Optional<String>` | Why the body is `raw`, such as `not_html`, `too_large` or `busy`; new values may appear |
| `raiseForOutcome()` | `Page` | Returns the page when delivered; throws `AbsentException` or `RefusedException` otherwise |

```java
try {
    Page page =
            client.fetch("https://example.com/doublecrawl-sdk-missing").raiseForOutcome();
    System.out.println(page.text());
} catch (AbsentException e) {
    System.out.println("no such page: " + e.page().status()); // no such page: 404
}
```

## Errors

Every exception the SDK throws is unchecked and extends `com.doublecrawl.errors.DoubleCrawlException`.

| Class | When | What to do |
| --- | --- | --- |
| `ValidationException` | An argument of a call was rejected locally; nothing was sent | Fix the argument the message names |
| `ConfigurationException` | A key is missing, or a client option is invalid | Fix the option, or set the key the message names |
| `ApiConnectionException` | The service could not be reached, something other than the service answered (`status()` is set then), or the Billing API answered with a body the SDK cannot read | Check connectivity to `api.doublecrawl.com`, retry later |
| `ApiTimeoutException` | The call's own timeout passed (extends `ApiConnectionException`) | Retry later; the request may have finished, so check the console's request logs first |
| `ApiUnavailableException` | No API server could be reached; `getCause()` is the last connection error, if any (extends `ApiConnectionException`) | Check connectivity to `api.doublecrawl.com`, retry later |
| `AbsentException`, `RefusedException` | Thrown by `page.raiseForOutcome()`; `page()` is the page | The target's answer: the page is on the error |
| `ApiException` | The service answered with an error. Base of the classes below | Read the code and message; report the request id if it persists |
| `BadRequestException` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried out | Fix the request; the message says what is wrong |
| `AuthenticationException` | 401: the key is unknown or revoked | Check the key, or create one at https://app.doublecrawl.com/keys |
| `InsufficientCreditsException` | 402 `credits_exhausted`: no credits left | Top up at https://app.doublecrawl.com |
| `LimitReachedException` | Any other 402: the key's or agent's monthly credit limit is reached | Raise the key's or agent's monthly limit in the console, or wait for next month |
| `PermissionDeniedException` | Any other 403: the key may not do this, or the workspace is suspended | Use a key that may do this |
| `TargetBlockedException` | 403 `target_blocked`, from older routers (newer routers pace these domains, see 429 `target_rate_limited`): the domain is on DoubleCrawl's restricted list (government sites); not fetched, not billed. If the URL redirected to a restricted domain, the fetch is billed and its content withheld. Extends `PermissionDeniedException` | Don't retry: fetch another site |
| `RateLimitException` | 429 `concurrency_limit_reached`: too many requests at once for the workspace or the key. 429 `target_rate_limited`: the target's domain is paced (government sites, 2 requests per second per domain across all DoubleCrawl users) and no slot came free in time; not fetched, not billed | `concurrency_limit_reached`: wait `retryAfterMs()` (1 s) or send fewer at once. `target_rate_limited`: retry after `retryAfterMs()` (the domain is paced for every DoubleCrawl user, so sending fewer does not help). Fetch never retries either |
| `TargetUnreachedException` | 502 `target_unreached`: the target could not be reached | Wait `retryAfterMs()`, then try again |
| `ServerException` | Any other 5xx | Retry later; report the request id if it persists |

An `ApiException` carries `status()`, `code()` (a stable machine-readable string, `"unknown"` when none was
sent), `getMessage()`, `requestId()` and `retryAfterMs()`; its `toString()` adds the status, code and request id
to the message, so a logged exception carries what support needs. Exception messages never contain your keys.

**Request ids.** A retried call's request id ends in `.r1`: it identifies that attempt, and the console finds it.

**Unreached, two ways.** When the service cannot reach the target at all, `fetch` fails with
`TargetUnreachedException` (`502 target_unreached`): there is no page. A returned page whose `outcome()` is
anything other than `DELIVERED` or `ABSENT` (`REFUSED`, `REQUEST_ERROR`, `UNREACHED` or `UNKNOWN`) makes
`raiseForOutcome()` fail with `RefusedException`.

```java
try {
    client.fetch("https://example.com/");
} catch (InsufficientCreditsException e) {
    System.out.println("top up at https://app.doublecrawl.com");
} catch (ApiException e) {
    System.out.println(
            e.status()
                    + " "
                    + e.code()
                    + " "
                    + e.requestId().orElse("-")
                    + " "
                    + e.retryAfterMs().orElse(-1));
}
```

## Retries

The SDK retries a failed call at most `maxRetries` times (default `1`), only in the cases below.

**`fetch`** waits about one second, and retries only when at least 90 seconds of the call's timeout are left
after the wait, and only on:

- a refused connection, for any method;
- no reachable API server (`ApiUnavailableException`), as its last connection error would be, and for any
  method when none was tried;
- a connection that broke off, gave no answer or was not made within 5 seconds, a 5xx from something other
  than the service, or a `500` from the service, for `GET` and `HEAD` only;
- a `502 target_unreached` that the service marks for an immediate retry, for any method.

An error answer whose `X-DD-Session-State` is `rotated` is never retried: the session now has a new identity,
and whether to go on under it is yours to decide.

A rejected TLS certificate is never retried.

With the default 95-second timeout, a retry fits only when the first attempt failed within about 4 seconds;
a later failure is returned as an error. A `GET` or `HEAD` whose answer was lost may still have reached the
target.

A retry carries the request id with `.r1`, `.r2`… appended. Everything else is returned or thrown as is, with
`retryAfterMs()` set when the service advises a wait, so you decide when to ask again.

**Billing calls** retry `429` and `503`, waiting the `Retry-After` the service sends (at most 30 seconds), or
else 1 s, 2 s, 4 s and so on, never more than 30 s per wait. When the wait would run past the call's timeout,
the call does not wait: it throws the `RateLimitException` or `ServerException` with its `retryAfterMs()`.

Set `maxRetries(0)` to turn retries off.

## Timeouts

`fetch` and billing calls have separate timeouts, each covering the whole call with its retries and waits:

- **`timeout`** (default 95 seconds) is for `fetch`, at least 90 seconds. Set it on the builder or per call on
  `FetchRequest`.
- **`billingTimeout`** (default 30 seconds) is for `billing()` calls. It is set on the builder only and can be
  any positive duration. `timeout` never changes it.

The service may work on a request for up to 85 seconds. A client that hangs up earlier gets no page, and the
request is still charged, so the `fetch` timeout cannot go below 90 seconds. The Java SDK has no way to cancel a
call mid-request: it returns when the answer arrives or its timeout passes. Interrupting the calling thread ends a
call only while it waits between attempts or for an API server.

A call that runs out of its own time throws `ApiTimeoutException`. Within that time, a `fetch` connect, TLS
handshake included, has at most 5 seconds. A connection that fails earlier, for example when those 5 seconds
pass, is an `ApiConnectionException` and is retried under the rules above.

```java
Page page =
        client.fetch(
                FetchRequest.builder("https://example.com/")
                        .timeout(Duration.ofSeconds(180))
                        .build());
```

## Sessions

Calls with the same session id leave from the same exit address with the same browser identity, for flows such as
pagination or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
use a session only when a flow needs one.
Pick any id of 1 to 128 characters from `A-Z a-z 0-9 . _ -`.

```java
FetchRequest request =
        FetchRequest.builder("https://example.com/").sessionId("checkout-42").build();
Page first = client.fetch(request);
Page second = client.fetch(request);
System.out.println(
        first.sessionState().orElse("") + " " + second.sessionState().orElse(""));
// new continued
```

`sessionState()` is `new` for the first call of a session, `continued` when the session was kept, and `rotated`
when the session moved to a new exit address: drop cookies and tokens tied to the old address, and sign in again
if the site needs it. DoubleCrawl does not store cookies; send them in the headers of each call. Send a session's
first call alone and wait for its answer; later calls can run in parallel. A session expires after 60 to 900 seconds idle, or 60 minutes after it began; the next call then reports `new`.

## Connections

`fetch` spreads calls over several API servers behind `api.doublecrawl.com` and skips one that does not answer. A
server that refuses the connection is skipped at once. One that does not connect within 5 seconds is skipped by
later calls; the same call moves on to another server only when its timeout is at least 100 seconds, because a call
needs 90 seconds left to start an attempt (at the default 95 seconds it ends with the unavailable error). Create one
client and share it between threads: it remembers which servers answer and reuses its connections.

Pass `nodes(List.of())` to send every call by hostname, for a proxy or a custom TLS setup. Calls also go by
hostname when the OkHttp client sends the base URL through a proxy: its `proxy(..)`, or a proxy its
`proxySelector(..)` picks (by default the JVM's, which reads system properties such as `https.proxyHost` and
`socksProxyHost`, not environment variables). Billing calls always go by hostname.

```java
DoubleCrawl plain = DoubleCrawl.builder().nodes(List.of()).build();
```

When no server can be reached, `fetch` throws `ApiUnavailableException`; its `getCause()` is the last connection
error.

## Billing

`client.billing()` reads the account of the billing key, which you create on the
[Keys page](https://app.doublecrawl.com/keys); the API key cannot. Credits are `long`s, timestamps are `Instant`s and
days are `LocalDate`s in UTC. Values the service may leave out are `Optional`s, and lists are unmodifiable.

| Method | Returns |
| --- | --- |
| `balance()` | `Balance`: `total()` and `lots()`, each with `id`, `source`, `amount`, `remaining`, `expiresAt`, `createdAt` |
| `usage()`, `usage(UsageQuery)` | `Usage`: `from()`, `to()`, `by()`, `items()` (`keyId`, `agentId`, `name`, `day`, `requests`, `credits`) and `totals()` |
| `invoices()`, `invoices(String cursor)` | `InvoicePage`: `items()` (`id`, `date`, `number`, `description`, `amountCents`, `status`, `pdfUrl`, `hostedUrl`) and `nextCursor()` |
| `keys()` | `List<Key>`: `id`, `name`, `owner`, `status`, `createdAt`, `lastUsedAt`; the key itself is never returned |
| `agents()` | `List<Agent>`: `id`, `name`, `client`, `owner`, `status`, `createdAt`, `lastUsedAt` |

`usage` reports one item per key or agent, or per key or agent and day with `byDay(true)`. Build the query with
`UsageQuery.builder().from(LocalDate).to(LocalDate).byDay(boolean)`; `from` is inclusive and **`to` is
exclusive**. Without them the service reports the last 30 days, today included.

```java
// Credits spent per day in November 2026
Usage usage =
        client.billing()
                .usage(
                        UsageQuery.builder()
                                .from(LocalDate.of(2026, 11, 1))
                                .to(LocalDate.of(2026, 12, 1))
                                .byDay(true)
                                .build());
for (UsageItem item : usage.items()) {
    System.out.println(item.day().orElseThrow() + " " + item.name() + " " + item.credits());
}
System.out.println("total " + usage.totals().credits());

// Every invoice, page by page
String cursor = null;
do {
    InvoicePage page = client.billing().invoices(cursor);
    for (Invoice invoice : page.items()) {
        System.out.println(
                invoice.date() + " " + invoice.amountCents() + " " + invoice.status());
    }
    cursor = page.nextCursor().orElse(null);
} while (cursor != null);
```

Billing errors map to the same classes as above (a bad billing key is an `AuthenticationException`); they carry
no request id.

## Development

See [CONTRIBUTING.md](https://github.com/doubledata/doublecrawl-sdk/blob/main/CONTRIBUTING.md).

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
