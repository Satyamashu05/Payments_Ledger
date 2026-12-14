# Viva answers

The 14 questions from Section 9 of the build plan, answered for this codebase. Both members should
be able to give every answer without notes. File names point to where the answer is in the code.

---

## 1. Why double-entry? What does "entries sum to zero" guarantee, and what does it not guarantee?

Every money movement is a transaction made of entries: a negative entry where money leaves an
account and positive entries where it arrives. A ₹200 transfer with a ₹1 fee is three entries:
sender −₹201, receiver +₹200, FEE account +₹1. They sum to zero, so money is never created or
destroyed, only moved. Because every transaction sums to zero, **all balances of a tenant together
also sum to zero** (the console's "Wallets & balances" total row shows ₹0.00).

It guarantees conservation: no rupee appears from nowhere or vanishes. It does **not** guarantee
that the money went to the *right* account (a transfer to the wrong wallet still sums to zero), that
the amount was right, that it was authorised, that it happened only once (that is idempotency's
job), or that a balance is non-negative.

Code: `LedgerService.transfer` builds the entries; `LedgerService.requireSumIsZero` refuses to
write an unbalanced set (a safety net that should never fire).

## 2. A client times out and retries. How does the idempotency key stop a second transfer? What if two retries arrive at the same moment?

Every POST to `/v1/topups` and `/v1/transfers` must carry an `Idempotency-Key`. The
`transactions` table has `UNIQUE (tenant_id, idempotency_key)` and stores a SHA-256 fingerprint of
the request (`request_hash`). On a retry, `replayIfSeen` finds the earlier transaction and returns
it unchanged with `Idempotent-Replayed: true`; no money moves. If the same key comes with a
*different* request (other amount or wallets), it is refused with `IDEMPOTENCY_KEY_REUSED`.

Two retries at the same moment: both lock the same accounts in the same order
(`lockAccounts`, `SELECT ... FOR UPDATE`), so the second waits until the first commits. It then
re-checks the key and finds the first one's transaction. As a last line of defence, the insert is
`ON CONFLICT (tenant_id, idempotency_key) DO NOTHING`; if it inserted nothing, the request is
answered as a replay. `LedgerConcurrencyTest.theSameRequestSentTenTimesAtOnceMovesMoneyOnce` fires
10 identical requests at once and checks that exactly one moved money.

## 3. Why lock accounts in ID order? Describe the deadlock that happens otherwise.

Request A transfers from wallet 7 to wallet 9 while request B transfers from 9 to 7. If each locked
"from" first, A holds 7 and waits for 9 while B holds 9 and waits for 7. Each waits for the other
forever: a deadlock (Postgres would detect it after a second and abort one, which is an error for
a client). `LedgerRepository.lockAccounts` always locks in **ascending account id** (a `TreeSet`),
fee account included, so both requests lock 7 first; the second simply waits for the first to
finish. `LedgerConcurrencyTest.fiftyParallelRandomTransfersKeepTheLedgerBalanced` runs 50 random
transfers at once between 5 wallets and checks that none failed with a deadlock and that the books
still balance.

The sender's balance is read **after** taking the lock, so two transfers cannot both see the same
balance and overspend (`parallelTransfersFromOneWalletNeverOverspend`).

## 4. Why not enforce sum-to-zero inside Postgres? What does the reconciler catch that a constraint cannot?

A `CHECK` constraint sees one row at a time. "The entries of transaction 42 sum to zero" is a rule
over many rows, and Postgres has no cross-row assertion. (A deferred constraint trigger could do it,
but it is slow, easy to bypass and hard to show working.) Single-row rules *are* constraints:
`amount_paise <> 0`, `balance_paise >= 0` for non-settlement accounts, `UNIQUE` idempotency key,
append-only triggers.

The reconciler (`reconciler/Reconciler.java`, every 5 s) checks the cross-row rules: every
transaction (plus its corrections) sums to zero, every stored balance equals the sum of its entries,
no non-settlement account is negative, one transaction per idempotency key. It catches bugs that
write *valid rows* that are wrong together, like the planted double-credit: each entry row is fine,
but the transaction sums to +₹X. It also attaches the **app version** that wrote the bad data,
which a constraint cannot do, and that is what the release gate needs.

## 5. Why is the settlement account allowed to go negative?

The settlement account represents the money the tenant's bank holds for it, seen from the ledger's
side. A top-up moves money *in* from the outside world: settlement −₹500, wallet +₹500. So
settlement goes negative by exactly the money that came in; its balance is minus the money the
tenant has put into the system. It is the one place where money "enters" the books, and it keeps
every transaction (including top-ups) summing to zero. The CHECK constraint
`accounts_no_negative_balance` exempts it, and so does the reconciler's NEGATIVE_BALANCE rule.

## 6. Walk through the path from git push to the change on screen. What happens when a test fails?

1. `git push` to GitHub. GitHub sends a webhook through ngrok to Jenkins ("GitHub hook trigger for
   GITScm polling"); Poll SCM every 5 minutes is the fallback.
2. Jenkins (`Jenkinsfile`): checkout → image tag = short commit hash → `mvnw compile` →
   `mvnw test` (unit, Testcontainers integration and concurrency tests against real Postgres and
   Redis) → `docker build` (React console built in a Node stage, jar in a JDK stage, JRE runtime) →
   Trivy scan (fails on any fixable CRITICAL) → Docker Hub credentials from Vault → push
   `<user>/payments-ledger:<commit>` → `ansible-playbook deploy.yml` (role `app`) → release gate.
3. Ansible applies the Deployment with the new image and `GIT_COMMIT`. A rolling update
   (maxUnavailable 0) starts new pods; each gets its secrets from Vault (init container), passes its
   readiness probe, and only then replaces an old pod.
4. Refresh the browser: the console footer shows the new commit from `/version`.

If a test fails, the `Tests` stage fails, JUnit results are published, and every later stage is
skipped: no image is built, nothing is pushed or deployed. The running version stays as it was.

## 7. How does GitHub's webhook reach a laptop, and what is the fallback?

Jenkins runs on the laptop, which has no public address. ngrok opens an outbound tunnel and gives a
public HTTPS URL that forwards to `localhost:8080`; that URL + `/github-webhook/` is registered as
the repository's webhook. The Jenkinsfile's `triggers { githubPush() }` reacts to it. Fallback:
`pollSCM('H/5 * * * *')`. Jenkins asks GitHub every 5 minutes whether `main` changed, which works
when ngrok is down (it only needs outbound internet). With no internet at all, `LOCAL_IMAGES=true`
lets a manually started build skip Docker Hub.

## 8. Where do secrets live, and how does a pod get the database password?

In HashiCorp Vault (`ansible/roles/vault`), namespace `vault`, kv-v2 engine at `secret/`:
`secret/ledger/db` (Postgres login), `secret/ledger/api-keys` (admin token, demo tenant keys),
`secret/dockerhub`. Nothing is in git, in a Kubernetes Secret used by the app, or in a manifest.

A pod gets the password like this (`k8s/vault-agent.yaml`): the API pod runs as ServiceAccount
`ledger-api`. Its init container `vault-agent` sends that ServiceAccount's token to Vault's
Kubernetes auth method. Vault asks the Kubernetes API (TokenReview) whether the token is genuine and
which ServiceAccount it belongs to, then gives a 15-minute Vault token with policy `ledger-api`
(read-only on `secret/ledger/db` and `secret/ledger/api-keys`). The agent renders
`/vault/secrets/ledger.properties` into an in-memory volume and exits; Spring Boot imports it
(`spring.config.import`). Postgres does the same with role `postgres` and reads the file through
`POSTGRES_PASSWORD_FILE`. Jenkins logs in with an AppRole (role id + secret id in its credential
store) and reads only the Docker Hub credentials and the admin token.

Vault restarts are unsealed automatically by a sidecar using the key Ansible stored at init (the
laptop stand-in for cloud KMS auto-unseal).

## 9. Why are rate limits kept in Redis rather than in each pod's memory?

The API runs 2 to 5 pods behind one Service, and requests are spread across them. With a bucket in
each pod's memory, a tenant limited to 5/s could send 5/s *to each pod*, i.e. up to 25/s, and the
real limit would change whenever the HPA scaled. One bucket per tenant in Redis, shared by every
pod, keeps the limit exact. The take-a-token step is one Lua script
(`ratelimit/token-bucket.lua`), which Redis runs atomically, so two pods can never both take the last
token; it uses Redis's clock so pods' clocks don't matter. If Redis is down the limiter fails open
(requests pass, a warning is logged) rather than taking payments down.

## 10. Which metric drives the HPA, and why a minimum of two replicas?

Average CPU utilisation of the API pods, target 60% of the 250m CPU request, from metrics-server
(`ansible/roles/app/templates/app.yaml.j2`). Request handling is CPU-bound (JSON, SHA-256 key
hashing, JDBC), and CPU needs no custom-metrics adapter. Scale-up has no stabilisation window (up to
+2 pods per 15 s); scale-down waits 2 minutes to avoid flapping.

Minimum two: a single pod is a single point of failure. A crash, an eviction, a node drain or a
rolling update would mean an outage; with two, one keeps serving while the other is replaced.

## 11. How does the rollback gate decide? How many bad writes reach the database first, and how are they repaired?

After Ansible deploys version X, `scripts/release-gate.sh X` runs the k6 "gate" scenario inside
the cluster: 60 s of normal mixed traffic (~18 transfers/s). The k6 Job then waits two reconciler
passes and asks `/admin/violations?version=X`. If X wrote **any** open violation, or the traffic
itself failed (server errors), the script runs `kubectl rollout undo deployment/ledger-api`, waits
for it, and exits 1, so the Jenkins build fails.

Bad writes: everything X wrote during its time live, i.e. the 60 s of gate traffic plus any real
traffic in that window. In the test run, 475 transactions (only transfers of ₹1,000+ trigger the
planted bug). The ledger is append-only, so they are never deleted. They are repaired with
correcting ADJUSTMENT transactions that point at the broken ones (`corrects_transaction_id`):
`make repair VERSION=X` (or "Repair" in the console) posts one correction per broken transaction
against the tenant's SETTLEMENT account. The business absorbs the cost; customers keep what they
were shown. On its next pass the reconciler sees each pair summing to zero and resolves the
violations. In the test, 475 corrections took 1.5 s.

To lower the number of bad writes further: a canary (send 10% of traffic to the new version first)
or a shorter gate window.

## 12. How does a log line travel from a pod to Kibana?

1. The API writes one ECS JSON line per request to stdout (`logging/RequestLogFilter.java`,
   `logging.structured.format.console=ecs`).
2. The container runtime writes stdout to a file on the node; the kubelet links it as
   `/var/log/containers/<pod>_<namespace>_<container>-<id>.log`.
3. Filebeat (DaemonSet, one per node) reads only `*_ledger_*.log`, unwraps the container log
   format, adds Kubernetes metadata (pod, namespace, node) and sends to Logstash on port 5044.
4. Logstash parses the JSON line into fields (`ledger.result`, `tenant.slug`, ...), tags request
   lines `event.dataset: ledger.request`, drops noise, and writes to the daily index
   `ledger-logs-YYYY.MM.dd` using its index template (amounts as numbers, tenants as keywords).
5. Kibana's "Payments Ledger" dashboard queries those indices. Measured: about 12 s from API call to
   searchable.

## 13. What does each Ansible role do, and why use roles at all?

- `cluster`: starts minikube (docker driver, sized for the laptop) if it isn't running and enables
  metrics-server (needed by the HPA).
- `vault`: runs Vault with an auto-unsealer, initialises it once, configures the kv engine, the
  Kubernetes and AppRole login methods and least-privilege policies, creates or adopts the secrets,
  issues the Jenkins AppRole, and builds the Docker Hub pull secret from Vault.
- `elk`: Elasticsearch, Logstash (pipeline + index template), Filebeat (DaemonSet + RBAC), Kibana,
  and a Job that loads the data view and dashboard.
- `app`: namespace, ServiceAccounts + Vault Agent config, Postgres StatefulSet, Redis, the API
  Deployment/Service/HPA. This is the only role Jenkins runs on every push.

Why roles: each concern is a self-contained unit with its own defaults, templates and files, so it
can be run alone (`make vault`, `make elk`, `make deploy`), changed without touching the others,
and reused. Every task is idempotent (it checks state before changing it), so `make up` can be run
again at any time and only fixes what differs.

## 14. What was the hardest bug in the project, and how did you find it?

Candidates from this project (pick the one you can tell best):

- **API pods crash-looped on first deploy of the rate limiter**, though every test passed.
  `kubectl logs --previous` showed "Failed to bind properties under spring.data.redis.port". Cause:
  Kubernetes injects `REDIS_PORT=tcp://10.x.x.x:6379` into every pod for a Service named `redis`,
  and our property read `${REDIS_PORT:6379}`. Fix: no env lookup for the port, and
  `enableServiceLinks: false` on the pods. Lesson: Testcontainers can't show you cluster wiring.
- **Postgres refused to start after moving secrets to Vault**: "both POSTGRES_PASSWORD and
  POSTGRES_PASSWORD_FILE are set". Ansible's default merge patch never removes fields, so the old
  `envFrom` stayed on the live StatefulSet. Fix: `apply: true` from then on, plus a one-time task
  that recreates workloads still referencing the old Secrets.
- **Logs arrived ~20 s late after a quiet minute.** Filebeat logged "connection reset by peer":
  Logstash's Beats input drops idle connections after 60 s, so the first batch after a pause failed
  and waited for a retry. Fix: `client_inactivity_timeout => 3600`.
- **Short log files never reached Kibana**: Filebeat's fingerprint file identity waits until a file
  is 1024 bytes, and a quiet Postgres restart writes less. Found by checking Filebeat's registry,
  which showed it had never opened the file. Fix: a 64-byte fingerprint.
