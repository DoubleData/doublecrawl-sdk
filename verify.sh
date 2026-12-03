#!/usr/bin/env bash
# Builds each language's example image and runs its live checks against the production API.
#   DOUBLECRAWL_API_KEY=... DOUBLECRAWL_BILLING_KEY=... ./verify.sh [node python go php ruby java]
# With no languages it checks all six. Exits 1 if any language fails.
set -euo pipefail
cd "$(dirname "$0")"

all=(node python go php ruby java)
langs=("$@")
[ ${#langs[@]} -gt 0 ] || langs=("${all[@]}")
for lang in "${langs[@]}"; do
  case " ${all[*]} " in
    *" ${lang} "*) ;;
    *) echo "unknown language: ${lang} (choose from: ${all[*]})" >&2; exit 2 ;;
  esac
done

if [ -z "${DOUBLECRAWL_API_KEY:-}" ] || [ -z "${DOUBLECRAWL_BILLING_KEY:-}" ]; then
  cat >&2 <<'EOF'
verify.sh calls the live API and needs both keys in the environment:
  export DOUBLECRAWL_API_KEY=...       # fetch key
  export DOUBLECRAWL_BILLING_KEY=...   # billing key
then run ./verify.sh again.
EOF
  exit 2
fi

results=()
failed=0
for lang in "${langs[@]}"; do
  echo "== ${lang}"
  result=ok
  if ! cmp -s LICENSE "${lang}/LICENSE"; then
    echo "${lang}/LICENSE is missing or differs from the root LICENSE" >&2
    result=FAIL
  elif ! docker build -q -f "examples/${lang}/Dockerfile" -t "doublecrawl-verify-${lang}" . > /dev/null \
    || ! docker run --rm -e DOUBLECRAWL_API_KEY -e DOUBLECRAWL_BILLING_KEY "doublecrawl-verify-${lang}"; then
    result=FAIL
  fi
  [ "${result}" = ok ] || failed=1
  results+=("$(printf '%-8s%s' "${lang}" "${result}")")
done

printf '\n%-8s%s\n' lang result
printf '%s\n' "${results[@]}"
exit "${failed}"
