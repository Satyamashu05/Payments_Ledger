#!/usr/bin/env bash
# Prints one field of a secret in Vault's kv store, logging in with the Jenkins AppRole.
#
#   VAULT_ROLE_ID=... VAULT_SECRET_ID=... scripts/vault-get.sh <path under secret/> <field>
#   e.g. scripts/vault-get.sh dockerhub token
#
# VAULT_ADDR defaults to the Vault NodePort on the minikube node (http://<node IP>:30820).
# The login token lives for 20 minutes and only ever exists in this process.
set -euo pipefail

SECRET_PATH="${1:?usage: vault-get.sh <path> <field>}"
FIELD="${2:?usage: vault-get.sh <path> <field>}"
: "${VAULT_ROLE_ID:?set VAULT_ROLE_ID (Jenkins credential vault-approle)}"
: "${VAULT_SECRET_ID:?set VAULT_SECRET_ID (Jenkins credential vault-approle)}"

if [ -z "${VAULT_ADDR:-}" ]; then
  node_ip="$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')"
  VAULT_ADDR="http://${node_ip}:30820"
fi

login="$(curl -sS -X POST "${VAULT_ADDR}/v1/auth/approle/login" \
  -d "{\"role_id\":\"${VAULT_ROLE_ID}\",\"secret_id\":\"${VAULT_SECRET_ID}\"}")"
token="$(printf '%s' "$login" | python3 -c 'import json,sys; print(json.load(sys.stdin)["auth"]["client_token"])' 2>/dev/null)" \
  || { echo "vault-get: AppRole login to ${VAULT_ADDR} failed: ${login}" >&2; exit 1; }

secret="$(curl -sS -H "X-Vault-Token: ${token}" "${VAULT_ADDR}/v1/secret/data/${SECRET_PATH}")"
printf '%s' "$secret" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["data"][sys.argv[1]])' "$FIELD" 2>/dev/null \
  || { echo "vault-get: cannot read field '${FIELD}' of secret/${SECRET_PATH}: ${secret}" >&2; exit 1; }
