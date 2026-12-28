# Changelog

## 0.2.0

- Markdown output: `FetchRequest` options `format(Format)` and `content(Content)`.
  `Page.format()` and `Page.formatReason()` say what came back; a page that cannot be converted arrives as the website sent it.
- `TargetBlockedException` for a 403 `target_blocked`.

## 0.1.0

- `DoubleCrawl` client, built with `DoubleCrawl.builder()` or `DoubleCrawl.fromEnv()`; thread-safe and
  `AutoCloseable`, optionally on your own `OkHttpClient`.
- `fetch(url)` and `fetch(FetchRequest)`: method, headers (multi-value), body, country, sessions, manual
  redirects, request ids and per-call timeout.
- `Page` with the target's status, headers and exact body bytes, `text()`, `json(Class)`, the outcome, session and
  redirect details, and `raiseForOutcome()`.
- Unchecked exceptions under `DoubleCrawlException`, mapped from the service's status and code.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Billing API: `balance()`, `usage()`, `invoices()`, `keys()` and `agents()`, as immutable types with `long`
  credits, `Instant` timestamps and `LocalDate` days, and retries on `429`/`503`.
- Connections: `fetch` spreads calls over the service's API servers, keeps a session on one server, leaves out a failing
  node for a while, moves a call that reached no node to the next one, and waits briefly while none is usable;
  `nodes(List<String>)` option and `ApiUnavailableException`. A `fetch` connect, TLS handshake included, has 5 s.
- Separate `timeout` (fetch, default 95 s) and `billingTimeout` (billing, default 30 s).
- Java 11 or newer, module name `com.doublecrawl`; depends on OkHttp 4.12 and Jackson 2.13 or newer.
