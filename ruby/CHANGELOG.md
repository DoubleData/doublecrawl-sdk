# Changelog

## 0.1.0

- `DoubleCrawl::Client` with `fetch(url, ...)`: method, headers (multi-value), body, country, sessions,
  manual redirects, request ids and a per-call timeout.
- `Page` with the target's status, headers and exact body bytes, `text`, `json`, the outcome, session and
  redirect details, and `raise_for_outcome`.
- Typed errors under `DoubleCrawl::Error`, mapped from the service's status and code.
- Safe retries: refused connections, broken connections and internal errors on `GET`/`HEAD`, and immediate
  retries the service asks for, always within the call's timeout.
- Billing API: `balance`, `usage`, `invoices`, `keys` and `agents` as frozen structs, with credits as
  `Integer`s, timestamps as UTC `Time`s, days as `Date`s and retries on `429`/`503`.
- Separate `timeout:` (fetch, default 165 s) and `billing_timeout:` (billing, default 30 s).
- Ruby 3.0 or newer; no runtime dependencies.
