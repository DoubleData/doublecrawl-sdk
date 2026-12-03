# contract

Shared test data every SDK replays. `fixtures.json` and `billing-openapi.json` are vendored: resync them, never edit them by hand.

`budgetMs` in `fixtures.json` is recorded fixture data, not the service's current budget per request.

| File | What | Source |
|---|---|---|
| `fixtures.json` | Wire cases for `POST /request`: request, response, expected outcome | service repo, commit in `SOURCE`; target hosts rewritten to `example.com` |
| `retry-advice.json` | Which failures are retried now, later or never | this repo: the service's retry rules as rows; edited by hand when they change |
| `billing-openapi.json` | OpenAPI 3 snapshot of the Billing API `/api/v1` | billing service repo, commit in `BILLING_SOURCE` |
| `billing/*.json` | Recorded Billing answers `{status, headers: [[name, value]], body}`, valid against `billing-openapi.json` | written by hand from the schemas |
| `nodes.json` | Router-node discovery, ordering and health cases: rendezvous order, `/nodes` answer reading, set merge, ejection and backoff on an injected clock (`at` in ms), and scenarios S1–S18 every SDK covers with a fake transport. IPs compare as strings by code unit, ascending, both for rendezvous ties and for the order of merge results and `usable`. An answer drops entries that are not IPv4 dotted-quad strings (no leading zeros, no whitespace), folds duplicates keeping the first, then keeps the first 64 | this repo: written by `scripts/gen-nodes-contract.mjs`; edit the generator, never the file |

Resync (needs `gh` with read access to the source repositories, named in the environment):

    CONTRACT_REPO=<owner/repo> scripts/sync-contract.sh <ref>                          # fixtures.json + SOURCE
    BILLING_REPO=<owner/repo> BILLING_SPEC_PATH=<path> scripts/sync-billing.sh <ref>   # billing-openapi.json + BILLING_SOURCE
