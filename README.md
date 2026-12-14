# Payments Ledger

Multi-tenant payments-ledger API with correctness-gated CI/CD.
CSE 816 Software Production Engineering capstone (team of two).

## What it does

Businesses (tenants) get an API key and hold wallets for their own customers.
Every money movement is a double-entry transaction whose entries sum to zero.
A reconciler checks the books continuously, and a Jenkins gate automatically
rolls back any release that breaks them.

## Architecture

_Diagram coming in M4._

GitHub → Jenkins → Docker Hub → Ansible → Kubernetes (minikube), with Vault, HPA and ELK.

Logs: ledger pod stdout (one JSON line per request) → Filebeat (DaemonSet) → Logstash →
Elasticsearch → Kibana, all in the `logging` namespace.

## Repository layout

| Path | Contents |
|---|---|
| `app/` | Spring Boot ledger API (Java 21), Dockerfile, tests |
| `app/src/main/resources/db/migration/` | PostgreSQL schema (Flyway): tenants, api_keys, accounts, transactions, entries |
| `api/openapi.yaml` | API contract: the four tenant operations and the admin API |
| `ansible/` | Roles `cluster` (minikube + metrics-server), `elk` (logging stack), `app` (Postgres + API) |
| `k8s/` | Static manifests used by the `app` role |
| `Jenkinsfile` | Build → tests → Docker build → Trivy → Docker Hub → Ansible deploy |

## Running it

| Command | What it does |
|---|---|
| `make up` | minikube + metrics-server, the ELK stack, the app image, Postgres and the API |
| `make down` | deletes the whole minikube cluster |
| `make keys` | prints `ADMIN_TOKEN`, `QUICKMART_API_KEY` and `RIDENOW_API_KEY` |
| `make kibana` | Kibana on http://localhost:5601 (port-forward) |
| `make elk` / `make deploy` | re-run only the logging stack / only the app |
| `make status` | pods and services in `ledger` and `logging` |

The API is on NodePort 30080 (`kubectl -n ledger port-forward svc/ledger-api 8081:80` also works).

Without Kubernetes: `docker compose up --build` runs the API on http://localhost:8081 with
Postgres, using fixed local-only keys (`quickmart-local-only-api-key`, `ridenow-local-only-api-key`,
admin token `admin-local-only-token`).

## Using the API

Every `/v1` request needs a tenant API key: `Authorization: Bearer <key>`. Only the SHA-256 hash
of a key is stored, and a key is shown once, when it is issued. Unknown, missing and revoked keys get
`401` with a `problem+json` body. The console page, `/version` and `/actuator/health` are the only
open paths.

```sh
eval "$(make -s keys | sed 's/^/export /')"
API=http://localhost:8081
QM="Authorization: Bearer $QUICKMART_API_KEY"

curl -s -H "$QM" -H 'Content-Type: application/json' -d '{"externalRef":"riya"}' $API/v1/wallets
curl -s -H "$QM" -H 'Content-Type: application/json' -d '{"externalRef":"aman"}' $API/v1/wallets
curl -s -H "$QM" -H 'Idempotency-Key: seed-1' -H 'Content-Type: application/json' \
     -d '{"walletId":1,"amountPaise":50000}' $API/v1/topups
curl -si -H "$QM" -H 'Idempotency-Key: pay-1' -H 'Content-Type: application/json' \
     -d '{"fromWalletId":1,"toWalletId":2,"amountPaise":20000}' $API/v1/transfers
# Send the same transfer again: "Idempotent-Replayed: true", and no money moves.
```

Demo tenants, created at start-up from the keys in the `ledger-api-keys` Secret:

| Tenant | Fee | Rate limit |
|---|---|---|
| QuickMart (grocery app) | 0.50% | 50 requests/s, burst 100 |
| RideNow (ride app) | 0.25% | 5 requests/s, burst 10 (low, for the rate-limit demo) |

Operators onboard more tenants and rotate keys with the admin API (`ADMIN_TOKEN`; tenant keys
are refused there):

```sh
ADMIN="Authorization: Bearer $ADMIN_TOKEN"
curl -s -H "$ADMIN" -H 'Content-Type: application/json' \
     -d '{"slug":"chaiwala","name":"Chaiwala","feeBps":40}' $API/admin/tenants   # returns the key once
curl -s -H "$ADMIN" -X POST   $API/admin/tenants/3/api-keys      # issue a new key
curl -s -H "$ADMIN" -X DELETE $API/admin/tenants/3/api-keys/3    # revoke the old one
```

## Logs and Kibana

The API writes one JSON line (Elastic Common Schema) per request, for example:

```json
{"@timestamp":"…","log":{"level":"INFO","logger":"ledger.request"},
 "service":{"name":"ledger-api","version":"<git commit>"},
 "message":"POST /v1/transfers 201 OK TRANSFER tenant=quickmart amount=20000 fee=100 replayed=false 12ms",
 "http":{"request":{"id":"…","method":"POST"},"response":{"status_code":201}},"url":{"path":"/v1/transfers"},
 "event":{"duration":12997166},"tenant":{"id":1,"slug":"quickmart"},
 "ledger":{"operation":"TRANSFER","from_account":1,"to_account":2,"amount_paise":20000,"fee_paise":100,
           "transaction_id":2,"idempotency_key":"pay-1","replayed":false,"rate_limited":false,"result":"OK"}}
```

`service.version` is the git commit, the same value stored in `transactions.app_version`.
`ledger.result` is `OK` or the error code (`INSUFFICIENT_FUNDS`, `UNAUTHORIZED`, …). API keys are
never logged.

Filebeat reads only the `ledger` namespace's container logs. Logstash parses the JSON into fields
and writes daily `ledger-logs-*` indices, with an index template that maps amounts as numbers and
tenants/results as keywords. `make kibana`, then open the dashboard **Payments Ledger: API requests**:
transfers completed, duplicate retries blocked, requests refused, requests per minute by result,
transfers per minute by tenant, and the latest request lines.

## Team

| Member A: Ledger and delivery pipeline | Member B: Platform, tenancy and observability |
|---|---|
| _name_ | _name_ |

## Measurements

| Metric | Value | When |
|---|---|---|
| Jenkins memory (idle) | 743 MiB | Phase 0 |
| minikube memory (empty cluster) | 545 MiB | Phase 0 |
| WSL memory used (Jenkins + empty minikube) | 4.0 GiB of 15 GiB | Phase 0 |
| Transfer via API → searchable in Elasticsearch | 12 s (17 s after 95 s without traffic) | M2, test minikube |
| Elasticsearch / Logstash / Filebeat memory (idle) | 1.5 GiB / 0.6 GiB / 44 MiB | M2, test minikube |