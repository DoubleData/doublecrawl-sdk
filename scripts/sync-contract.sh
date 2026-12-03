#!/usr/bin/env bash
# Vendors the service's contract/fixtures.json at one commit, rewrites every target host
# to example.com, drops the generator's source path, checks that no other host is left, and
# records which commit.
#   CONTRACT_REPO=<owner/repo> scripts/sync-contract.sh <ref: a SHA, branch or tag>
set -euo pipefail
repo="${CONTRACT_REPO:?set CONTRACT_REPO to the owner/repo that holds contract/fixtures.json}"
ref="${1:?usage: CONTRACT_REPO=<owner/repo> scripts/sync-contract.sh <ref>}"
root="$(cd "$(dirname "$0")/.." && pwd)"
tmp="${root}/contract/fixtures.json.tmp"
trap 'rm -f "$tmp"' EXIT
sha="$(gh api "repos/${repo}/commits/${ref}" --jq .sha)"
gh api -H "Accept: application/vnd.github.raw" \
  "repos/${repo}/contents/contract/fixtures.json?ref=${sha}" \
  | sed -E 's#https://[a-z0-9.-]+\.(com|pl|de)/#https://example.com/#g' \
  | jq 'del(.generatedBy)' > "${tmp}"
jq -e '.version == 1 and (.cases | length) > 0' "${tmp}" > /dev/null
# Every URL host in the cases, including inside request and response bodies, must be example.com
# or an IP literal (the cases about refused private targets).
if ! jq -e '[.cases | .. | (strings, (objects | .bodyBase64 // empty | @base64d))
            | scan("https?://([^/\"\\\\:?#]+)") | .[0]] | all(. == "example.com" or test("^[0-9.]+$"))' "${tmp}" > /dev/null; then
  echo "a case URL host other than example.com survived the rewrite; fix the rewrite before vendoring" >&2
  exit 1
fi
mv "${tmp}" "${root}/contract/fixtures.json"
echo "${sha}" > "${root}/contract/SOURCE"
echo "contract/fixtures.json from ${sha}"
