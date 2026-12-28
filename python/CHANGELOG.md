# Changelog

## 0.2.0

- Markdown output: `fetch` arguments `format` (`"raw"`, `"markdown"`) and `content` (`"full"`, `"main"`).
  `page.format` and `page.format_reason` say what came back; a page that cannot be converted arrives as the website sent it.
- `TargetBlockedError` for a 403 `target_blocked`.

## 0.1.0

- `DoubleCrawl` and `AsyncDoubleCrawl` (asyncio) clients with `fetch(url, ...)`: method, headers (multi-value), body,
  country, sessions, manual redirects, request ids and a per-call timeout.
- `Page` with the target's status, headers and exact body bytes, `text()`, `json()`, the outcome, session and
  redirect details, and `raise_for_outcome()`.
- Typed errors under `DoubleCrawlError`, mapped from the service's status and code; client options are
  checked when the client is built.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Connections: `fetch` spreads calls over the service's API servers, keeps a session on one server, leaves out a failing
  node for a while, moves a call that reached no node to the next one, and waits briefly while none is usable;
  `nodes` option and `APIUnavailableError`. A `fetch` connect and its TLS handshake have 5 s each.
- Billing API: `balance()`, `usage()`, `invoices()`, `keys()` and `agents()` as pydantic models, with credits
  as `int`s, timestamps as aware `datetime`s and retries on `429`/`503`.
- Separate `timeout` (fetch, default 95 s) and `billing_timeout` (billing, default 30 s).
- Your own `httpx.Client` or `httpx.AsyncClient` through `http_client`, `httpx.MockTransport` included.
- Python 3.9 or newer; depends on `httpx` and `pydantic` 2; ships `py.typed`.
