#!/usr/bin/env bash
# A performance run: k6 scenario + the invariant checker on the same run id.
#
#   ./load-tests/run-load.sh accept [rate] [duration]     # throughput + accept latency   (default 1000/s, 60s)
#   ./load-tests/run-load.sh saga   [rate] [duration]     # time to CONFIRMED, suppliers at 50–200 ms (default 50/s, 3m)
#
# Exit 0 only if the k6 thresholds AND every invariant pass. Results in load-tests/results/<run-id>.*
set -euo pipefail

SCENARIO="${1:?usage: run-load.sh accept|saga [rate] [duration]}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RESULTS="$ROOT/load-tests/results"
RUN_ID="${RUN_ID:-${SCENARIO}$(date +%m%d%H%M%S)}"
# ENV_FILE: defaults to the small-machine sizing; set it empty (ENV_FILE=) for the full-size defaults (CI, 16 GB+).
ENV_FILE="${ENV_FILE-$ROOT/load-tests/lean.env}"
COMPOSE=(docker compose --project-directory "$ROOT")
[ -n "$ENV_FILE" ] && COMPOSE+=(--env-file "$ENV_FILE")
COMPOSE+=(--profile tools)
export MSYS_NO_PATHCONV=1
mkdir -p "$RESULTS"

ARGS=(-e SCENARIO="$SCENARIO" -e RUN_ID="$RUN_ID")
[ -n "${2:-}" ] && ARGS+=(-e RATE="$2")
[ -n "${3:-}" ] && ARGS+=(-e DURATION="$3")

set +e
"${COMPOSE[@]}" run --rm "${ARGS[@]}" k6 run /load-tests/k6/bookings.js 2>&1 | tee "$RESULTS/$RUN_ID.k6.log"
K6=${PIPESTATUS[0]}
"${COMPOSE[@]}" run --rm invariant-checker --run-id "$RUN_ID" --timeout "${CHECK_TIMEOUT:-10m}" \
  | tee "$RESULTS/$RUN_ID.checker.log"
CHECKER=${PIPESTATUS[0]}
set -e

echo "k6 thresholds: $([ "$K6" = 0 ] && echo PASS || echo FAIL);  invariants: $([ "$CHECKER" = 0 ] && echo PASS || echo FAIL)"
[ "$K6" = 0 ] && [ "$CHECKER" = 0 ]
