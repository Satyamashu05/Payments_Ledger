#!/usr/bin/env bash
# Calls the ledger's admin API from the laptop: a temporary port-forward to the API, and the admin
# token read from Vault. Prints the JSON answer.
#
#   scripts/admin-call.sh GET  /admin/violations/summary
#   scripts/admin-call.sh POST /admin/corrections/version/<commit>
set -euo pipefail

METHOD="${1:?usage: admin-call.sh <METHOD> <path> [json body]}"
API_PATH="${2:?usage: admin-call.sh <METHOD> <path> [json body]}"
BODY="${3:-}"

root_token="$(kubectl -n vault get secret vault-root-token -o jsonpath='{.data.token}' | base64 -d)"
admin_token="$(kubectl -n vault exec vault-0 -c vault -- env VAULT_TOKEN="$root_token" \
  vault kv get -field=admin_token secret/ledger/api-keys)"

port=$(( 20000 + RANDOM % 10000 ))
kubectl -n ledger port-forward svc/ledger-api "${port}:80" >/dev/null 2>&1 &
forward=$!
trap 'kill "$forward" 2>/dev/null || true' EXIT
for _ in $(seq 1 40); do curl -s -o /dev/null "http://localhost:${port}/version" && break; sleep 0.25; done

curl -sS -X "$METHOD" -H "Authorization: Bearer ${admin_token}" -H 'Content-Type: application/json' \
  ${BODY:+-d "$BODY"} "http://localhost:${port}${API_PATH}" | python3 -m json.tool
