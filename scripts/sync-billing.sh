#!/usr/bin/env bash
# Vendors the Billing API OpenAPI snapshot at one commit, and records which.
#   BILLING_REPO=<owner/repo> BILLING_SPEC_PATH=<path in that repo> scripts/sync-billing.sh <ref: a SHA, branch or tag>
set -euo pipefail
repo="${BILLING_REPO:?set BILLING_REPO to the owner/repo that holds the Billing API OpenAPI snapshot}"
path="${BILLING_SPEC_PATH:?set BILLING_SPEC_PATH to the snapshot path inside BILLING_REPO}"
ref="${1:?usage: BILLING_REPO=<owner/repo> BILLING_SPEC_PATH=<path> scripts/sync-billing.sh <ref>}"
root="$(cd "$(dirname "$0")/.." && pwd)"
tmp="${root}/contract/billing-openapi.json.tmp"
trap 'rm -f "$tmp"' EXIT
sha="$(gh api "repos/${repo}/commits/${ref}" --jq .sha)"
gh api -H "Accept: application/vnd.github.raw" "repos/${repo}/contents/${path}?ref=${sha}" > "${tmp}"
jq -e '.paths | length > 0' "${tmp}" > /dev/null
mv "${tmp}" "${root}/contract/billing-openapi.json"
echo "${sha}" > "${root}/contract/BILLING_SOURCE"
echo "contract/billing-openapi.json from ${sha}"
