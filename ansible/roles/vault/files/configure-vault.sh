#!/bin/sh
# Configures Vault for the Payments Ledger. Ansible copies this into the Vault pod and runs it with
# the root token. Safe to run again and again: every step checks before it changes anything, and
# secrets that already exist are never replaced (keys handed out to clients must stay valid).
#
# Environment: VAULT_TOKEN (root token), APP_NAMESPACE, optional DOCKERHUB_USERNAME/DOCKERHUB_TOKEN,
# optional OLD_* values adopted from the Kubernetes Secrets used before Vault existed.
set -eu
export VAULT_ADDR=http://127.0.0.1:8200

random() { head -c 96 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c "$1"; }

# --- Secret engine and login methods -------------------------------------------------------------
vault secrets list | grep -q '^secret/' || vault secrets enable -path=secret -version=2 kv
vault auth list | grep -q '^kubernetes/' || vault auth enable kubernetes
vault auth list | grep -q '^approle/' || vault auth enable approle

# Vault runs inside the cluster, so it checks pods' ServiceAccount tokens against the API server
# with its own ServiceAccount (see the system:auth-delegator binding).
vault write auth/kubernetes/config kubernetes_host="https://kubernetes.default.svc:443" >/dev/null

# --- Policies: each workload may read only what it needs -----------------------------------------
vault policy write ledger-api - >/dev/null <<'EOF'
path "secret/data/ledger/db"       { capabilities = ["read"] }
path "secret/data/ledger/api-keys" { capabilities = ["read"] }
EOF
vault policy write postgres - >/dev/null <<'EOF'
path "secret/data/ledger/db" { capabilities = ["read"] }
EOF
vault policy write loadgen - >/dev/null <<'EOF'
path "secret/data/ledger/api-keys" { capabilities = ["read"] }
EOF
vault policy write jenkins - >/dev/null <<'EOF'
path "secret/data/dockerhub"       { capabilities = ["read"] }
path "secret/data/ledger/api-keys" { capabilities = ["read"] }
EOF

# --- Who may log in as what: ServiceAccount (in a namespace) -> policy --------------------------
for role in ledger-api postgres loadgen; do
  vault write "auth/kubernetes/role/$role" \
    bound_service_account_names="$role" \
    bound_service_account_namespaces="$APP_NAMESPACE" \
    token_policies="$role" token_ttl=15m token_max_ttl=1h >/dev/null
done

# Jenkins runs outside the cluster: it logs in with an AppRole (role id + secret id kept in
# Jenkins' credential store) and gets a 20-minute token for each build.
vault write auth/approle/role/jenkins token_policies=jenkins token_ttl=20m token_max_ttl=1h \
  secret_id_ttl=0 >/dev/null

# --- The secrets themselves (created once, then kept) --------------------------------------------
vault kv get secret/ledger/db >/dev/null 2>&1 || vault kv put secret/ledger/db \
  username=ledger database=ledger password="${OLD_DB_PASSWORD:-$(random 32)}" >/dev/null

vault kv get secret/ledger/api-keys >/dev/null 2>&1 || vault kv put secret/ledger/api-keys \
  admin_token="${OLD_ADMIN_TOKEN:-$(random 40)}" \
  quickmart_api_key="${OLD_QUICKMART_API_KEY:-plk_$(random 43)}" \
  ridenow_api_key="${OLD_RIDENOW_API_KEY:-plk_$(random 43)}" >/dev/null

# Docker Hub credentials are updated whenever new ones are supplied.
if [ -n "${DOCKERHUB_USERNAME:-}" ] && [ -n "${DOCKERHUB_TOKEN:-}" ]; then
  vault kv put secret/dockerhub username="$DOCKERHUB_USERNAME" token="$DOCKERHUB_TOKEN" >/dev/null
fi

echo "Vault is configured"
