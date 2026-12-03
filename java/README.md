<div align="center">

# DoubleCrawl for Java

[![Maven Central](https://img.shields.io/maven-central/v/com.doublecrawl/doublecrawl?color=2f6feb)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl)
[![Java](https://img.shields.io/badge/java-11%2B-555)](https://central.sonatype.com/artifact/com.doublecrawl/doublecrawl)
[![License: MIT](https://img.shields.io/badge/license-MIT-4c1)](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)

[Website](https://doublecrawl.com) · [Console](https://app.doublecrawl.com) · [Docs](https://doublecrawl.com/docs/) · [All SDKs](https://github.com/doubledata/doublecrawl-sdk#readme)

</div>

<!-- x-release-please-start-version -->
```kotlin
implementation("com.doublecrawl:doublecrawl:0.1.0")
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
- [The `Page`](#the-page)
- [Errors](#errors)
- [Retries](#retries)
- [Timeouts](#timeouts)
- [Sessions](#sessions)
- [Router nodes](#router-nodes)
- [Billing](#billing)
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
    implementation("com.doublecrawl:doublecrawl:0.1.0")
}
```

Gradle (Groovy DSL):

```groovy
dependencies {
    implementation 'com.doublecrawl:doublecrawl:0.1.0'
}
```

Maven:

```xml
<dependency>
  <groupId>com.doublecrawl</groupId>
  <artifactId>doublecrawl</artifactId>
  <version>0.1.0</version>
</dependency>
```
<!-- x-release-please-end -->

You need two keys from the [console](https://app.doublecrawl.com): an **API key** (`ddr_…`) to fetch pages and,
if you read credits, usage or invoices from code, a **Billing API key** (`dcb_…`), called the billing key below.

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
| `nodes(List<String>)` | | discovered | Fixed [router nodes](#router-nodes) for `fetch`; an empty list sends by hostname |

A key set on the builder wins over its environment variable; an empty or blank key counts as not set, and
surrounding whitespace is trimmed. A missing key is not an error when you build the client: the first call that
needs it throws `ConfigurationException`, so a fetch-only program needs no billing key. An invalid option makes
`build()` throw `ConfigurationException`: a `timeout` under 90 seconds, a `billingTimeout` that is not positive,
either timeout over 24 hours, a negative `maxRetries`, a base URL that fails the URL check below, has a query or
fragment, or that OkHttp cannot use, a key containing characters a header cannot carry, or `nodes` with an entry
that is not an IPv4 address such as `"192.0.2.1"`.

When you pass your own `OkHttpClient`, the SDK builds on it, turns off its redirects, connection retries and read
timeout for its own calls, gives `fetch` a 5-second connect timeout, and leaves it open when the `DoubleCrawl`
client is closed. Its `Dns` finds the router nodes; with a proxy on it, `fetch` goes by hostname:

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

Arguments are checked before anything is sent: a bad URL, header name, id, country, redirect mode or timeout
makes `build()` (or `fetch(url)`) throw `ValidationException` and nothing is sent.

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
| `sessionState()` | `Optional<String>` | `new`, `continued` or `rotated` |
| `retryAfterMs()` | `OptionalLong` | How long the service advises waiting before asking again |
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

| Class | When |
| --- | --- |
| `ValidationException` | An argument of a call was rejected locally; nothing was sent |
| `ConfigurationException` | A key is missing, or a client option is invalid |
| `ApiConnectionException` | The service could not be reached, something other than the service answered (`status()` is set then), or the Billing API answered with a body the SDK cannot read |
| `ApiTimeoutException` | The call's own timeout passed (extends `ApiConnectionException`) |
| `ApiUnavailableException` | No router node was usable; `getCause()` is the last node's error, if any (extends `ApiConnectionException`) |
| `AbsentException`, `RefusedException` | Thrown by `page.raiseForOutcome()`; `page()` is the page |
| `ApiException` | The service answered with an error. Base of the classes below |
| `BadRequestException` | 400, 404, 405, 408, 413 or 422: the request is malformed or cannot be carried |
| `AuthenticationException` | 401: the key is unknown or revoked |
| `InsufficientCreditsException` | 402 `credits_exhausted`: no credits left |
| `LimitReachedException` | Any other 402: the key's or agent's monthly credit limit is reached |
| `PermissionDeniedException` | 403: the key may not do this |
| `RateLimitException` | 429: too many requests |
| `TargetUnreachedException` | 502 `target_unreached`: the target could not be reached |
| `ServerException` | Any other 5xx |

An `ApiException` carries `status()`, `code()` (a stable machine-readable string, `"unknown"` when none was
sent), `getMessage()`, `requestId()` and `retryAfterMs()`; its `toString()` adds the status, code and request id
to the message, so a logged exception carries what support needs. Exception messages never contain your keys.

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
- no usable router node (`ApiUnavailableException`), as its last node's error would be, and for any method
  when no node was tried;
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

- **`timeout`** (default 95 seconds) is for `fetch`. It must be at least 90 seconds, because the service may
  spend up to 85 seconds on one request. Set it on the builder or per call on `FetchRequest`.
- **`billingTimeout`** (default 30 seconds) is for `billing()` calls. It is set on the builder only and can be
  any positive duration. `timeout` never changes it.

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

Calls with the same session id leave from the same exit address with the same fingerprint, for flows such as a
login or a cart. Inside a session a refused request is returned at once, with no retry on another route, so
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

## Router nodes

The fetch API runs on several router nodes behind `api.doublecrawl.com`. `fetch` connects to them by address
itself, instead of leaving the choice to the system's resolver:

- **Finding them.** The first call reads the hostname's IPv4 addresses through the client's `Dns` (by default
  the system resolver, the hosts file included), waiting at most 5 seconds; after that the SDK asks a node for
  the current list every 30 seconds, every 5 seconds while a node is left out or a call waits. A call starts
  the refresh on a background daemon thread and does not wait for it. An address leaves the list after three
  answers without it. While no address is known, calls go by hostname.
- **Sessions.** Calls with the same session id go to the same node while it is usable; calls without one are
  spread at random. A session also works on another node, so a move is not an error; the same node only lets the
  service reuse what it holds for the session.
- **Failures.** A node whose connection is refused, not made within 5 seconds (TLS handshake included), or fails
  the TLS handshake is left out for 5 seconds, then 10, 20 and 60 while it keeps failing, and the call moves on
  to the next node with the same request id: the first node never saw it. A connection that drops after the
  request was sent, or a call that runs out of time, is not moved to another node, because the node may have
  acted on it; it goes through the [retry rules](#retries). A move needs at least 90 seconds of the call's
  timeout left: after a connect that took the full 5 seconds, the default 95-second timeout leaves less, and the
  call throws `ApiUnavailableException`; a `timeout` of 100 seconds leaves room to move on.
- **No usable node.** The call waits for one, at most 10 seconds and never so long that less than 90 seconds of
  its timeout would be left (with the default 95-second timeout, about 5 seconds), then throws
  `ApiUnavailableException`, whose `getCause()` is the last node's error.

The certificate is always checked against the base URL's host, and `Host` is that host. The list of nodes, their
health and the waiting calls belong to one client: create one client and share it between threads.

Routing applies when `baseUrl` is `https` with a hostname (not an IP address or `localhost`). Calls go by
hostname instead when the OkHttp client sends the base URL through a proxy: its `proxy(..)`, or a proxy its
`proxySelector(..)` picks (by default the JVM's, which reads system properties such as `https.proxyHost` and
`socksProxyHost`, not environment variables). The `nodes` option overrides the default:

```java
// Only these nodes, never refreshed; also with an http:// base URL.
DoubleCrawl pinned = DoubleCrawl.builder().nodes(List.of("192.0.2.10", "192.0.2.11")).build();
// By hostname, as without routing.
DoubleCrawl plain = DoubleCrawl.builder().nodes(List.of()).build();
```

A proxy wins over `nodes`. Billing calls always go by hostname.

## Billing

`client.billing()` reads the account of the billing key. Credits are `long`s, timestamps are `Instant`s and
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

## License

[MIT](https://github.com/doubledata/doublecrawl-sdk/blob/main/LICENSE)
