# contract

Shared test data every SDK replays. `fixtures.json` and `billing-openapi.json` are vendored: resync them, never edit them by hand.

`budgetMs` in `fixtures.json` is recorded fixture data, not the service's current budget per request.

| File | What | Source |
|---|---|---|
| `fixtures.json` | Wire cases for `POST /request`: request, response, expected outcome | service repo, commit in `SOURCE`; target hosts rewritten to `example.com` |
| `retry-advice.json` | Which failures are retried now, later or never | this repo: the service's retry rules as rows; edited by hand when they change |
| `billing-openapi.json` | OpenAPI 3 snapshot of the Billing API `/api/v1` | billing service repo, commit in `BILLING_SOURCE` |
| `billing/*.json` | Recorded Billing answers `{status, headers: [[name, value]], body}`, valid against `billing-openapi.json` | written by hand from the schemas |

Resync (needs `gh` with read access to the source repositories, named in the environment):

    CONTRACT_REPO=<owner/repo> scripts/sync-contract.sh <ref>                          # fixtures.json + SOURCE
    BILLING_REPO=<owner/repo> BILLING_SPEC_PATH=<path> scripts/sync-billing.sh <ref>   # billing-openapi.json + BILLING_SOURCE
