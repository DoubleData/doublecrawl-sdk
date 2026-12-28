# Changelog

## 0.2.0

- Markdown output: `FetchOptions.Format` (`"raw"`, `"markdown"`) and `FetchOptions.Content` (`"full"`, `"main"`).
  `Page.Format` and `Page.FormatReason` say what came back; a page that cannot be converted arrives as the website sent it.
- `KindTargetBlocked` for a 403 `target_blocked`. `errors.Is` with `ErrPermissionDenied` still matches it; a direct
  `err.Kind == KindPermissionDenied` no longer does.

## 0.1.0

- `Client` from `New(opts ...Option)` with `Fetch(ctx, url, *FetchOptions)`: method, headers (multi-value),
  body, country, sessions, manual redirects, request ids and per-call timeout; every call honours its `ctx`.
- `Page` with the target's status, headers and exact body bytes, `Text()`, `JSON(v)`, the outcome, session and
  redirect details, and `CheckOutcome()`.
- One `*Error` type with a `Kind` per failure and sentinels for `errors.Is` (`ErrAuthentication`,
  `ErrInsufficientCredits`, ...), mapped from the service's status and code.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Connections: `Fetch` spreads calls over the service's API servers, keeps a session on one server, leaves out a failing
  node for a while, moves a call that reached no node to the next one, and waits briefly while none is usable;
  `WithNodes` option and `KindUnavailable` / `ErrUnavailable`. A `Fetch` connect, TLS handshake included, has
  5 s.
- Billing API through `Client.Billing()`: `Balance`, `Usage`, `Invoices`, `Keys` and `Agents`, with credits as
  `int64`, timestamps as `time.Time` and retries on `429`/`503`.
- Separate `WithTimeout` (fetch, default 95 s) and `WithBillingTimeout` (billing, default 30 s).
- Go 1.23 or newer; standard library only.
