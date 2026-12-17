# Payments Ledger

Multi-tenant payments-ledger API with correctness-gated CI/CD.
CSE 816 Software Production Engineering capstone (team of two).

Businesses (tenants) get API keys and hold wallets for their own customers. Every money movement is
a double-entry transaction whose entries sum to zero, a fee is charged per transfer, and each tenant
is rate-limited separately. A reconciler checks the books every 5 seconds, and the Jenkins pipeline
rolls back any release that breaks them, with no human involved.

## Architecture

```mermaid
flowchart LR
    dev([git push]) --> gh[GitHub]
    gh -- webhook via ngrok<br/>Poll SCM fallback --> jenkins

    subgraph laptop [Laptop]
      jenkins[Jenkins<br/>build · tests · Trivy<br/>push · deploy · release gate]
      subgraph k8s [minikube]
        subgraph ns_ledger [namespace ledger]
          api[ledger-api<br/>Spring Boot + React console<br/>HPA 2-5 pods]
          pg[(Postgres<br/>ledger)]
          redis[(Redis<br/>rate limits)]
          k6[k6 Job<br/>traffic / gate]
        end
        subgraph ns_vault [namespace vault]
          vault[Vault<br/>+ auto-unsealer]
        end
        subgraph ns_logging [namespace logging]
          fb[Filebeat] --> ls[Logstash] --> es[(Elasticsearch)] --> kb[Kibana]
        end
      end
    end

    jenkins -- AppRole: Docker Hub token --> vault
    jenkins -- image --> hub[(Docker Hub)]
    hub -- authenticated pull --> api
    jenkins -- ansible-playbook --> k8s
    api --> pg
    api --> redis
    api -. secrets at start-up<br/>Vault Agent init container .-> vault
    pg -. password .-> vault
    api -. stdout JSON lines .-> fb
    k6 --> api
```

**Request path:** `RequestLogFilter` (one JSON log line per request) → `ApiKeyAuthFilter` (Bearer
API key, SHA-256 lookup) → `RateLimitFilter` (Redis token bucket per tenant) → controller →
`LedgerService` (accounts locked in ascending id order, idempotency key checked, entries sum to zero,
fee to the FEE account) → Postgres.

**Release path:** push → Jenkins: compile → tests (unit, Testcontainers integration and concurrency
against real Postgres + Redis) → Docker build (React console + jar) → Trivy (fails on CRITICAL) →
Docker Hub credentials from Vault → push → Ansible deploy (rolling, zero downtime) → **release gate**:
60 s of k6 traffic, then the reconciler is asked about the new version → on any violation,
`kubectl rollout undo` and a failed build.

## Repository layout

| Path | Contents |
|---|---|
| `app/src/main/java/.../money` | Wallet top-ups and transfers, idempotency, ordered locking, corrections |
| `app/src/main/java/.../tenant` | Tenants, hashed API keys, auth filter, admin API, demo tenants |
| `app/src/main/java/.../ratelimit` | Per-tenant token bucket in Redis (`resources/ratelimit/token-bucket.lua`) |
| `app/src/main/java/.../reconciler` | Continuous invariant checks, violations per app version |
| `app/src/main/java/.../logging` | One ECS JSON log line per request |
| `app/src/main/java/.../ops` | Usage metering and the console's ledger views |
| `app/console/` | Ops console (React + TypeScript + Vite), built into the API image |
| `app/src/main/resources/db/migration/` | PostgreSQL schema (Flyway) |
| `api/openapi.yaml` | API contract: tenant API and admin API |
| `ansible/roles/` | `cluster` (minikube), `vault`, `elk`, `app` |
| `k8s/` | Static manifests used by the `app` role, and the k6 Job |
| `loadtest/traffic.js` | k6 scenarios: `gate`, `hpa`, `ratelimit` |
| `scripts/` | Release gate, traffic runner, Vault helper, admin calls, image preload |
| `docs/demo.md` | Demo runbook |

## Running it

Prerequisites (Linux or WSL2, 16 GB RAM): Docker, minikube, kubectl, Ansible with the
`kubernetes.core` collection and the Python `kubernetes` package, Java 21 (tests), Jenkins for the
pipeline. See [minimum specs](#minimum-specs).

```sh
export DOCKERHUB_USERNAME=... DOCKERHUB_TOKEN=...   # optional: kept in Vault for Jenkins and pulls
make up          # minikube -> Vault -> ELK -> app image -> Postgres, Redis, API (about 15 min the first time)
make keys        # ADMIN_TOKEN, QUICKMART_API_KEY, RIDENOW_API_KEY (read from Vault)
```

| Command | What it does |
|---|---|
| `make up` / `make down` | build everything from nothing / delete the whole cluster |
| `make vault` / `make elk` / `make deploy` | re-run one role |
| `make status` | pods and services in `ledger`, `logging`, `vault` |
| `make keys` | the admin token and demo tenant keys |
| `make jenkins-vault-creds` | the AppRole login to store in Jenkins as credential `vault-approle` |
| `make traffic` / `make load-hpa` / `make load-ratelimit` | k6 scenarios inside the cluster (`DURATION=120s` to change) |
| `make violations` | open/resolved ledger violations per app version |
| `make repair VERSION=<commit>` | correct everything a rolled-back version broke |
| `make kibana` / `make vault-ui` | port-forward Kibana (:5601) / Vault (:8200) |
| `make preload` | cache every third-party image locally (demo without internet) |

The API and console are on NodePort 30080, or `kubectl -n ledger port-forward svc/ledger-api 8081:80`
→ http://localhost:8081.

**Jenkins, once:** add credential `vault-approle` (Username with password) from
`make jenkins-vault-creds`; point the job at this repository's `Jenkinsfile`; enable "GitHub hook
trigger for GITScm polling". The pipeline reads the Docker Hub token from Vault on each build.

**Without Kubernetes:** `docker compose up --build` runs the API and console on
http://localhost:8081 with Postgres and Redis and fixed local-only keys
(`quickmart-local-only-api-key`, `ridenow-local-only-api-key`, admin token `admin-local-only-token`).

## Using the API

Every `/v1` request needs a tenant API key: `Authorization: Bearer <key>`. Only the SHA-256 hash of
a key is stored; a key is shown once, when issued. Amounts are integer paise (₹1 = 100 paise).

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
# Same request again: "Idempotent-Replayed: true", no money moves.
curl -s -H "$QM" $API/v1/usage          # transfers, volume, fees
```

| Demo tenant | Fee | Rate limit |
|---|---|---|
| QuickMart (grocery app) | 0.50% | 50 requests/s, burst 100 |
| RideNow (ride app) | 0.25% | 5 requests/s, burst 10 (low, for the rate-limit demo) |

Over the limit: `429` with `Retry-After`. Errors are `application/problem+json` with a `code`
(`INSUFFICIENT_FUNDS`, `IDEMPOTENCY_KEY_REUSED`, `RATE_LIMITED`, …). The operator API (`/admin/**`,
`ADMIN_TOKEN` only) onboards tenants, rotates and revokes keys, lists usage, accounts, transactions
and violations, and posts corrections. Full contract: [`api/openapi.yaml`](api/openapi.yaml).

## Ops console

http://localhost:8081, sign in with `ADMIN_TOKEN`:
- **Tenants & usage**: fee, limits, metered transfers, volume and fees per tenant.
- **Wallets & balances**: every account of a tenant. The total is always ₹0.00 (double-entry).
- **Ledger entries**: newest transactions with their entries and the app version that wrote them.
- **Transfer**: act as a tenant with its own key. "Send again (same key)" shows an idempotent replay.
- **Violations**: what the reconciler found, per version, with one-click **Repair**.
- Footer: version and commit of the running API (push, refresh, see the new commit).

## Correctness gate and repair

The reconciler (`reconciler/Reconciler.java`) checks every 5 s that every transaction plus its
corrections sums to zero, every balance equals the sum of its entries, no account except SETTLEMENT
is negative, and there is one transaction per idempotency key. Each violation is stored and logged
with the **app version** (git commit) that wrote the bad data.

After each deploy, `scripts/release-gate.sh <commit>` sends 60 s of k6 traffic, asks
`/admin/violations?version=<commit>`, and on any violation runs `kubectl rollout undo` and fails the
build. The ledger is append-only, so bad writes are repaired, not deleted: `make repair
VERSION=<commit>` posts a correcting ADJUSTMENT for each broken transaction (against the tenant's
SETTLEMENT account) and the reconciler resolves the violations on its next pass.

## Logs and Kibana

The API writes one JSON line (Elastic Common Schema) per request: tenant, operation, accounts,
amount, fee, result (`OK` or the error code), idempotent replay, rate limited, duration, and
`service.version` = git commit on every line. Filebeat ships the `ledger` namespace's container logs
to Logstash, which parses them into the daily `ledger-logs-*` indices. `make kibana` → dashboard
**Payments Ledger**: transfers completed, duplicate retries blocked, failures, violations found;
transfers per minute by tenant; requests by result; 429s per tenant; violations by version;
latency p50/p99; the newest request lines. Panels are generated by
`ansible/roles/elk/files/kibana/build-dashboard.py`.

## How to break it

Each of these is safe to try on the demo cluster and shows a defence at work.

| Break it | What happens |
|---|---|
| Merge branch `demo/double-credit` (a "cashback" that credits 1% with no matching debit) | Tests pass, deploy succeeds, the release gate finds hundreds of UNBALANCED_TRANSACTION violations from that commit, rolls back, build fails. `make repair VERSION=<commit>` fixes the books. |
| Send the same transfer twice (same `Idempotency-Key`) | Second answer is the first transaction, `Idempotent-Replayed: true`, no money moves. Same key + different body: `422 IDEMPOTENCY_KEY_REUSED`. |
| Fire 50 transfers at once between 5 wallets | No deadlock (ascending-id locking), no overspend, books balance (`LedgerConcurrencyTest`). |
| `make load-ratelimit` | RideNow gets 429s; QuickMart, sending as fast, gets none. |
| `kubectl -n ledger delete deploy redis` | The limiter fails open: requests keep working, a warning is logged; `make deploy` brings Redis back. |
| `kubectl -n ledger delete pod -l app=ledger-api --wait=false` (one pod) | The other replica keeps serving (minimum 2); the Deployment replaces the pod. |
| `kubectl -n vault delete pod vault-0` | The sidecar unseals the new Vault pod within seconds; new API pods get their secrets as before. |
| Use another tenant's wallet id, a revoked key, or no key | `404 WALLET_NOT_FOUND` / `401 UNAUTHORIZED`. |
| `UPDATE entries SET amount_paise = 1` in psql | Refused: the ledger tables are append-only (trigger). |
| Add a fixable CRITICAL CVE to the image | The Trivy stage fails the build before anything is pushed. |

## Measurements

Measured twice, with the k6 scenarios in `loadtest/traffic.js`:

- **Demo laptop:** Windows 11 + WSL2 (Ubuntu 24.04), 16 CPUs, 15 GiB for WSL; minikube with
  8 CPUs and 10 GiB; the full stack running (Vault, ELK, Jenkins, the real webhook pipeline).
- **Dev MacBook:** a test minikube cluster (6 CPUs, 6.4 GB) used during development.

The two machines give numbers of the same order, so the results are reproducible.

| Metric | Demo laptop | Dev MacBook | How |
|---|---|---|---|
| Throughput (HPA scenario) | 207.6 requests/s sustained for 3 min (59,334 requests), 0% errors | 198.7 requests/s sustained, 0% errors | `make load-hpa`, 250 req/s target |
| Latency, normal traffic | p50 10.2 ms · p95 34.4 ms · p99 40.6 ms (17.3 req/s) | p50 9.2 ms · p95 14.8 ms · p99 36.5 ms (18 transfers/s) | `make traffic`, 2 pods |
| Latency under load | p50 5.7 ms · p95 387 ms · p99 1,552 ms (tail while 2 pods ran at 122% CPU, before scale-out) | p50 3.4 ms · p95 39.6 ms · p99 469 ms (during scale-out) | `make load-hpa` |
| HPA scale-out | 2 → 4 pods, all ready ~2 min 20 s after the start of the ramp (CPU 122% of the 60% target) | 2 → 4 pods, new pods ready ~15 s after the HPA decision; ~2.5 min from start of ramp | `kubectl get hpa` during `make load-hpa` |
| Rate limit isolation | RideNow: 891 × 429 · QuickMart: 0 × 429 | RideNow: 892 × 429 of ~1,200 requests · QuickMart: 0 × 429 | `make load-ratelimit` |
| Release gate, bad version | ≥ 500 violations found, rolled back in 24 s | 475 violations found, rolled back in 25 s, gate total 1 min 52 s | `scripts/release-gate.sh` on the planted bug |
| Repair | 485 corrections in 1.3 s; open violations 0 on the next pass (≤ 5 s) | 475 corrections in 1.5 s; open violations 0 on the next pass (≤ 5 s) | `make repair` |
| Transfer → searchable in Kibana | not measured | 12 s (17 s after 95 s without traffic) | API call, then poll Elasticsearch |
| Push to live | ~1 min 38 s from commit to the new version serving (webhook → tests → Trivy → push → Ansible deploy); the release gate then adds ~1.5 min of verification | n/a (no team Jenkins) | `git push`, then poll `/version` until it shows the new commit |
| RAM, app side | | 1.8 GiB for the node with API ×2, Postgres, Redis, Vault and kube-system | `kubectl top node`, idle |
| RAM, logging side | | Elasticsearch 1.5 GiB · Logstash 0.6 GiB · Filebeat 44 MiB | `kubectl top pods -n logging`, idle (M2) |
| Peak RAM (whole stack under load) | minikube 7.46 GiB of 10 GiB (API ×4, Postgres, Redis, Vault, ELK), plus Jenkins ~0.75 GiB | | `docker stats` on the minikube container during `make load-hpa` |
| Jenkins memory (idle) | 743 MiB | | Phase 0 |
| minikube memory (empty cluster) | 545 MiB | | Phase 0 |

## Minimum specs

| | Minimum | Why |
|---|---|---|
| RAM | 16 GB | minikube gets 10 GiB (`ansible/roles/cluster/defaults`): ~2 GiB app side, ~3 GiB ELK incl. Kibana, up to 3 more API pods under load; plus Jenkins (~0.75 GiB) and the OS |
| CPU | 8 cores (4 works, slower) | the HPA demo needs spare CPU for 5 API pods and k6 |
| Free disk | 40 GB | ~8 GB of images inside minikube (ELK alone ~3 GB), the same again in Docker's cache for `make preload`, build cache, Jenkins workspace. A full disk stalls Docker itself |
| OS | Linux, or Windows 11 with WSL2 | the node IP must be reachable from the host (NodePorts, Vault for Jenkins) |

## Team

| Member A: Ledger and delivery pipeline | Member B: Platform, deployment and observability |
|---|---|
| Agam Manash Roy (IMT2023131) | Satyam Dewangan (IMT2023545) |
