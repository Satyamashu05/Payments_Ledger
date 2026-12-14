#!/usr/bin/env bash
# Runs a k6 traffic scenario inside the cluster as a Kubernetes Job and prints its summary.
#
#   scripts/traffic.sh gate      [duration] [expected-version]   normal mixed traffic (release gate)
#   scripts/traffic.sh hpa       [duration]                      ramp up load until the HPA scales out
#   scripts/traffic.sh ratelimit [duration]                      RideNow over its limit, QuickMart not
#
# Exit code: 0 if k6 finished with all thresholds met, 1 otherwise. The full k6 output is printed.
set -euo pipefail

SCENARIO="${1:-gate}"
DURATION="${2:-60s}"
EXPECTED_VERSION="${3:-}"
NAMESPACE=ledger
JOB="traffic-${SCENARIO}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

case "$SCENARIO" in gate|hpa|ratelimit) ;; *) echo "unknown scenario: $SCENARIO" >&2; exit 2 ;; esac

# The script goes in as a ConfigMap, so editing loadtest/traffic.js needs no image build.
kubectl -n "$NAMESPACE" create configmap k6-scripts --from-file=traffic.js="$ROOT/loadtest/traffic.js" \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null
kubectl -n "$NAMESPACE" delete job "$JOB" --ignore-not-found --wait=true >/dev/null

sed -e "s/__SCENARIO__/${SCENARIO}/g" -e "s/__DURATION__/${DURATION}/g" \
    -e "s/__RUN_ID__/$(date +%s)/g" -e "s/__EXPECTED_VERSION__/${EXPECTED_VERSION}/g" \
    "$ROOT/k8s/loadgen-job.yaml" | kubectl apply -f - >/dev/null
echo "k6 scenario '${SCENARIO}' started (${DURATION} of load); waiting for job/${JOB} ..."

# Wait for the Job to succeed or fail (not just one of the two, so failures don't hang the build).
seconds="${DURATION%s}"; [[ "$seconds" =~ ^[0-9]+$ ]] || seconds=300
deadline=$(( $(date +%s) + seconds + 600 ))
status=""
while [ "$(date +%s)" -lt "$deadline" ]; do
  status="$(kubectl -n "$NAMESPACE" get job "$JOB" -o jsonpath='{.status.succeeded}/{.status.failed}')"
  case "$status" in 1/*) break ;; */1) break ;; esac
  sleep 5
done

kubectl -n "$NAMESPACE" logs "job/${JOB}" -c k6 --tail=-1 || true
case "$status" in
  1/*) echo "k6 scenario '${SCENARIO}': thresholds met"; exit 0 ;;
  */1) echo "k6 scenario '${SCENARIO}': FAILED (thresholds not met or k6 error)"; exit 1 ;;
  *)   echo "k6 scenario '${SCENARIO}': timed out"; exit 1 ;;
esac
