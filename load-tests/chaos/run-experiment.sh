#!/usr/bin/env bash
# One chaos experiment = steady booking traffic + one injected failure + recovery + the invariant checker.
#
#   ./load-tests/chaos/run-experiment.sh <experiment> [rate] [duration]
#
# Experiments (one per row of the failure matrix in docs/architecture.md §7):
#   kill-booking     SIGKILL booking-service mid-saga, restart it          (saga resumes where it stopped)
#   kill-payment     SIGKILL payment-service mid-charge, restart it        (unknown charges resolved, never doubled)
#   kill-broker      SIGKILL one Kafka broker, restart it                  (RF 3 / min ISR 2: nothing lost)
#   kill-connect     SIGKILL Kafka Connect (Debezium), restart it          (outbox resumes from the slot: RPO 0)
#   pause-postgres   freeze Postgres, then thaw it                         (nothing acknowledged that was not stored)
#   flaky-suppliers  30% errors, 5% timeouts, 10% lost responses           (holds retried with the same key)
#   flaky-psp        30% errors, 30% lost responses, 200 ms latency        (charge-then-lose-the-answer trap)
#
# Timeline: traffic starts; at FAULT_AT the fault is injected; it lasts FAULT_FOR; traffic runs to DURATION; then the
# checker waits (up to CHECK_TIMEOUT) for every booking to settle and asserts every invariant. Exit 0 = PASS.
# Results: load-tests/results/<run-id>.* and one line in load-tests/results/chaos-summary.csv.
#
# Prerequisites: the platform and the five services are up (load-tests/README.md), Docker CLI and curl on the host.
set -euo pipefail

EXPERIMENT="${1:?usage: run-experiment.sh <experiment> [rate] [duration]}"
RATE="${2:-${RATE:-30}}"
DURATION="${3:-${DURATION:-3m}}"
FAULT_AT="${FAULT_AT:-45}"
FAULT_FOR="${FAULT_FOR:-20}"
CHECK_TIMEOUT="${CHECK_TIMEOUT:-5m}"
RUN_ID="${RUN_ID:-${EXPERIMENT//-/}$(date +%m%d%H%M%S)}"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RESULTS="$ROOT/load-tests/results"
# ENV_FILE: defaults to the small-machine sizing; set it empty (ENV_FILE=) for the full-size defaults (CI, 16 GB+).
ENV_FILE="${ENV_FILE-$ROOT/load-tests/lean.env}"
COMPOSE=(docker compose --project-directory "$ROOT")
[ -n "$ENV_FILE" ] && COMPOSE+=(--env-file "$ENV_FILE")
mkdir -p "$RESULTS"
export MSYS_NO_PATHCONV=1                      # Git Bash: do not rewrite /load-tests/... container paths

log() { printf '%s  %s\n' "$(date +%H:%M:%S)" "$*" | tee -a "$RESULTS/$RUN_ID.chaos.log"; }

wait_healthy() {                               # prints the seconds until the container is healthy (or running)
  local container=$1 start=$SECONDS state
  while :; do
    state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}'               "$container" 2>/dev/null || true)
    { [ "$state" = healthy ] || [ "$state" = running ]; } && break
    if (( SECONDS - start > 180 )); then echo "timeout"; return 0; fi
    sleep 1
  done
  echo $(( SECONDS - start ))
}

put_json() { curl -fsS -X PUT -H 'Content-Type: application/json' "$1" -d "$2" > /dev/null; }

HEALTHY_SUPPLIERS='{"defaults":{"minLatencyMs":20,"maxLatencyMs":80,"errorRate":0,"timeoutRate":0,"lostResponseRate":0}}'
HEALTHY_PSP='{"errorRate":0,"lostResponseRate":0,"latency":"PT0.05S"}'

inject() {
  case "$EXPERIMENT" in
    kill-booking)    docker kill tourledger-booking-service > /dev/null ;;
    kill-payment)    docker kill tourledger-payment-service > /dev/null ;;
    kill-broker)     docker kill tourledger-kafka-2 > /dev/null ;;
    kill-connect)    docker kill tourledger-kafka-connect > /dev/null ;;
    pause-postgres)  docker pause tourledger-postgres > /dev/null ;;
    flaky-suppliers) put_json localhost:8102/api/v1/admin/simulation \
                       '{"defaults":{"minLatencyMs":20,"maxLatencyMs":200,"errorRate":0.3,"timeoutRate":0.05,"lostResponseRate":0.1}}' ;;
    flaky-psp)       put_json localhost:8103/api/v1/admin/psp-simulation \
                       '{"errorRate":0.3,"lostResponseRate":0.3,"latency":"PT0.2S"}' ;;
    *) echo "unknown experiment $EXPERIMENT" >&2; exit 2 ;;
  esac
}

recover() {                                    # prints the recovery time in seconds (restart → healthy), or 0
  case "$EXPERIMENT" in
    kill-booking)    docker start tourledger-booking-service > /dev/null; wait_healthy tourledger-booking-service ;;
    kill-payment)    docker start tourledger-payment-service > /dev/null; wait_healthy tourledger-payment-service ;;
    kill-broker)     docker start tourledger-kafka-2 > /dev/null; wait_healthy tourledger-kafka-2 ;;
    kill-connect)    docker start tourledger-kafka-connect > /dev/null; wait_healthy tourledger-kafka-connect ;;
    pause-postgres)  docker unpause tourledger-postgres > /dev/null; echo 0 ;;
    flaky-suppliers) put_json localhost:8102/api/v1/admin/simulation "$HEALTHY_SUPPLIERS"; echo 0 ;;
    flaky-psp)       put_json localhost:8103/api/v1/admin/psp-simulation "$HEALTHY_PSP"; echo 0 ;;
  esac
}

log "experiment $EXPERIMENT, run $RUN_ID: ${RATE} bookings/s for $DURATION, fault at ${FAULT_AT}s for ${FAULT_FOR}s"
put_json localhost:8102/api/v1/admin/simulation "$HEALTHY_SUPPLIERS"
put_json localhost:8103/api/v1/admin/psp-simulation "$HEALTHY_PSP"

"${COMPOSE[@]}" --profile tools run --rm -e SCENARIO=steady -e RATE="$RATE" -e DURATION="$DURATION" \
  -e MAX_ATTEMPTS=10 -e RUN_ID="$RUN_ID" k6 run --quiet /load-tests/k6/bookings.js > "$RESULTS/$RUN_ID.k6.log" 2>&1 &
K6_PID=$!

sleep "$FAULT_AT"
log "inject: $EXPERIMENT"
inject
sleep "$FAULT_FOR"
log "recover"
RECOVERY_S=$(recover)
log "recovered: healthy ${RECOVERY_S}s after the restart"

wait "$K6_PID" || log "k6 reported failed thresholds (see $RUN_ID.k6.log)"
log "traffic done: $(tr '\n' ' ' < "$RESULTS/$RUN_ID.expect")"

set +e
"${COMPOSE[@]}" --profile tools run --rm invariant-checker --run-id "$RUN_ID" --timeout "$CHECK_TIMEOUT" \
  | tee "$RESULTS/$RUN_ID.checker.log"
VERDICT=${PIPESTATUS[0]}
set -e

CONVERGED=$(grep -o 'converged after [0-9]*s\|after [0-9]*s' "$RESULTS/$RUN_ID.checker.log" | grep -o '[0-9]*' | tail -1)
[ -f "$RESULTS/chaos-summary.csv" ] || echo "run_id,experiment,rate,duration,recovery_s,converged_after_s,verdict" > "$RESULTS/chaos-summary.csv"
echo "$RUN_ID,$EXPERIMENT,$RATE,$DURATION,$RECOVERY_S,${CONVERGED:-?},$([ "$VERDICT" = 0 ] && echo PASS || echo FAIL)" \
  >> "$RESULTS/chaos-summary.csv"
log "verdict: $([ "$VERDICT" = 0 ] && echo PASS || echo FAIL)"
exit "$VERDICT"
