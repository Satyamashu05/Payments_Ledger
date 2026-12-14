#!/usr/bin/env bash
# Post-deploy correctness gate, run by Jenkins right after "Deploy with Ansible".
#
#   scripts/release-gate.sh <version>      (version = the git commit just deployed)
#
# 1. Sends 60 s of normal traffic to the version just deployed (k6 Job inside the cluster).
# 2. Asks the reconciler how many open violations that version wrote (the k6 Job does this at
#    the end and prints GATE_OPEN_VIOLATIONS=<n>).
# 3. If there are any, or the traffic itself failed, rolls the Deployment back to the previous
#    version and exits 1, which fails the build. Otherwise exits 0.
#
# The bad writes made during the test stay in the ledger (it is append-only) and stay reported as
# open violations until an operator posts corrections: POST /admin/corrections.
set -euo pipefail

VERSION="${1:?usage: release-gate.sh <version>}"
DURATION="${GATE_DURATION:-60s}"
NAMESPACE=ledger
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

echo "=== Release gate for version ${VERSION}: ${DURATION} of traffic, then ask the reconciler ==="
traffic_ok=true
output="$("$ROOT/scripts/traffic.sh" gate "$DURATION" "$VERSION" 2>&1)" || traffic_ok=false
echo "$output"
open="$(echo "$output" | sed -n 's/.*GATE_OPEN_VIOLATIONS=\(-\{0,1\}[0-9][0-9]*\).*/\1/p' | tail -n 1)"

reason=""
if [ -z "$open" ] || [ "$open" -lt 0 ]; then
  reason="could not get the reconciler's verdict"
elif [ "$open" -gt 0 ]; then
  reason="the reconciler found ${open} open ledger violation(s) written by ${VERSION}"
elif [ "$traffic_ok" != true ]; then
  reason="the traffic run failed (server errors or thresholds not met)"
fi

if [ -z "$reason" ]; then
  echo "=== GATE PASSED: ${VERSION} kept the books balanced under traffic ==="
  exit 0
fi

echo "=== GATE FAILED: ${reason}. Rolling back. ==="
started=$(date +%s)
kubectl -n "$NAMESPACE" rollout undo deployment/ledger-api
kubectl -n "$NAMESPACE" rollout status deployment/ledger-api --timeout=300s
now_running="$(kubectl -n "$NAMESPACE" get deployment ledger-api \
  -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="GIT_COMMIT")].value}')"
echo "=== Rolled back to ${now_running} in $(( $(date +%s) - started )) s. ==="
echo "Repair the bad writes: GET /admin/violations?version=${VERSION}, then POST /admin/corrections."
exit 1
