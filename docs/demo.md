# Demo runbook (about 10 minutes)

Section 8 of the build plan, step by step: what to run, what to show, what to say.
Rehearse it three times with a timer; anything that fails twice gets fixed before demo day.

## The day before

```sh
make preload            # every image local: the demo survives without internet
make down && make up    # prove a clean start works (about 15 minutes)
make keys               # admin token + QuickMart / RideNow keys (from Vault)
```

- Jenkins: credential `vault-approle` exists (`make jenkins-vault-creds`), the last build is green,
  the ngrok tunnel is up and GitHub's webhook shows a green tick for its last delivery.
- Branch `demo/double-credit` exists on GitHub and is **not** merged.

## 30 minutes before

Open these tabs (one browser window, in this order):

1. Ops console: `kubectl -n ledger port-forward svc/ledger-api 8081:80`, then http://localhost:8081,
   signed in with `ADMIN_TOKEN`. Paste QuickMart's key into the Transfer tab.
2. Kibana: `make kibana`, then http://localhost:5601, dashboard **Payments Ledger**, last 30 minutes.
3. Jenkins: the pipeline's page.
4. GitHub: the repository, with the pull request from `demo/double-credit` prepared.

Terminals: one with `kubectl -n ledger get hpa,pods -w`, one free for commands.
Run `make traffic` once so Kibana has fresh data.

## The script

| # | Do | Show and say | Time |
|---|---|---|---|
| 1 | `make status` | Pods in `ledger` (API ×2, Postgres, Redis), `vault`, `logging`. "Secrets come from Vault, logs go to ELK, the API scales with an HPA." | 1 min |
| 2 | Edit the footer text in `app/console/src/App.tsx`, commit, push. While Jenkins runs, explain the architecture (README diagram). When the build is green, refresh the console. | New commit hash in the footer. Point at the Jenkins stages: tests, Trivy, Vault, Docker Hub, Ansible, release gate. | 3 min |
| 3 | Console → Transfer: QuickMart, two wallets, ₹200, **Send**, then **Send again (same key)**. Then Ledger entries. | Same transaction id, badge "Idempotent replay: no money moved". Three entries: debit, credit, fee. Wallets tab: total ₹0.00 ✓ (double-entry). | 1 min |
| 4 | `make load-ratelimit` | RideNow at 4× its limit gets 429s, QuickMart gets none. Kibana: "429s per tenant" shows only RideNow. | 1 min |
| 5 | `make load-hpa` | HPA terminal: CPU passes 60%, replicas 2 → 4 → 5. Kibana: requests/minute climb, latency stays low. | 1 min |
| 6 | Merge the `demo/double-credit` pull request. | Jenkins: tests pass (the bug only shows on transfers of ₹1,000+), deploy, then the release gate: the reconciler finds hundreds of violations by the new version, automatic rollback, build red. Console → Violations and Kibana "Violations by version". | 2-3 min |
| 7 | `make repair VERSION=<bad commit>` (or Violations → **Repair**) | One correction per broken transaction; within 5 s the version shows 0 open. Wallets: total back to ₹0.00 ✓. | 30 s |

**After step 7, undo the merge** so the next push doesn't redeploy the bug:
`git revert -m 1 <merge commit> && git push` (that build passes the gate).

## If something goes wrong

| Symptom | Fix |
|---|---|
| Jenkins didn't start after the push | Webhook or ngrok down. Click "Build Now"; Poll SCM also picks it up within 5 minutes. |
| Docker Hub / internet down | Build with parameters → `LOCAL_IMAGES` ✓ (needs `make preload` done). |
| A pod is stuck in `Init` | Its vault-agent can't reach Vault: `kubectl -n vault get pods` (the unsealer unseals within 5 s of a restart; `make vault` fixes anything else). |
| Kibana shows nothing | Time range "last 30 minutes"; `make traffic`; check `kubectl -n logging get pods`. |
| HPA stays at 2 | metrics-server needs ~1 minute of data: run `make load-hpa` a little longer (`DURATION=240s`). |
| Console says 401 | Admin token changed after `make down && make up`: run `make keys` again and sign in again. |

Backup: the screen recording of a full pipeline run (step 2 and step 6) in the team drive.
