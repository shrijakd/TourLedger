#!/usr/bin/env bash
# The whole chaos suite, one experiment after another (each one ends with the invariant checker).
#   ./load-tests/chaos/run-all.sh [rate] [duration]
# Summary: load-tests/results/chaos-summary.csv. Exit 0 only if every experiment passed.
set -uo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
failed=0
for experiment in kill-booking kill-payment kill-broker kill-connect pause-postgres flaky-suppliers flaky-psp; do
  bash "$DIR/run-experiment.sh" "$experiment" "${1:-30}" "${2:-3m}" || failed=$((failed + 1))
done
echo "chaos suite: $failed experiment(s) failed"
exit $(( failed > 0 ))
