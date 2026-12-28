# Changelog

## 0.2.0

- Markdown output: `fetch` options `format` (`'raw'`, `'markdown'`) and `content` (`'full'`, `'main'`).
  `page.format` and `page.formatReason` say what came back; a page that cannot be converted arrives as the website sent it.
- `TargetBlockedError` for a 403 `target_blocked`.

## 0.1.1

- Published as `@doublecrawl/sdk`, with npm provenance.

## 0.1.0

First release.

- `DoubleCrawl` client with `fetch(url, options)`: method, headers (an object, `Headers`, a `Map` or pairs, with
  multiple values), body, country, sessions, manual redirects, request ids, per-call timeout and `AbortSignal`.
- `Page` with the target's status, headers and exact body bytes, `text()`, `json()`, the outcome, session and
  redirect details, and `raiseForOutcome()`.
- Typed errors under `DoubleCrawlError`, mapped from the service's status and code.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Connections: `fetch` spreads calls over the service's API servers, keeps a session on one server, leaves out a failing
  node for a while, moves a call that reached no node to the next one, and waits briefly while none is usable;
  `nodes` option and `APIUnavailableError`. A `fetch` connect, TLS handshake included, has 5 s.
- Billing API: `balance()`, `usage()`, `invoices()`, `keys()` and `agents()`, with credits as numbers,
  timestamps as `Date`s and retries on `429`/`503`.
- Separate `timeoutMs` (fetch, default 95 s) and `billingTimeoutMs` (billing, default 30 s).
- ES modules and CommonJS builds with TypeScript types; Node.js 18.14 or newer; no runtime dependencies.
