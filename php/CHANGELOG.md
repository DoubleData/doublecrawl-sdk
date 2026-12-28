# Changelog

## 0.2.0

- Markdown output: `fetch` arguments `format` (`raw`, `markdown`) and `content` (`full`, `main`).
  `$page->format` and `$page->formatReason` say what came back; a page that cannot be converted arrives as the website sent it.
- `TargetBlockedException` for a 403 `target_blocked`.

## 0.1.0

- `DoubleCrawl` client with `fetch($url, ...)`: method, headers (multi-value), body, country, sessions, manual
  redirects, request ids and a per-call timeout, as named arguments.
- `Page` with the target's status, headers and exact body bytes, `text()`, `json()`, `header()`, the outcome,
  session and redirect details, and `raiseForOutcome()`.
- Typed exceptions under `DoubleCrawlException`, mapped from the service's status and code.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Connections: `fetch` spreads calls over the service's API servers, keeps a session on one server, leaves out a failing
  node for a while, moves a call that reached no node to the next one, and waits briefly while none is usable;
  `nodes` argument and `ApiUnavailableException`. Needs `ext-curl`; the node list is refreshed inline, at most 2
  seconds per call. A `fetch` connect, its TLS handshake included, has 5 seconds.
- Billing API: `balance()`, `usage()`, `invoices()`, `keys()` and `agents()` as readonly objects, with credits as
  `int`s, timestamps as `DateTimeImmutable` and retries on `429`/`503`.
- Separate `timeout` (fetch, default 95 s) and `billingTimeout` (billing, default 30 s).
- Keys from arguments or `DOUBLECRAWL_API_KEY` / `DOUBLECRAWL_BILLING_KEY`, read from `$_ENV`, `$_SERVER` or
  `getenv()`; every client option is checked when the client is built.
- Your own Guzzle client through `httpClient`.
- PHP 8.1 or newer; depends on Guzzle 7.9 or newer.
