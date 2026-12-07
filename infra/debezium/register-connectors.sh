#!/usr/bin/env bash
# Registers (or updates) every connector in infra/debezium/connectors/*.json.
# Uses PUT /connectors/<name>/config, which is an UPSERT: re-running is safe and applies config changes.
#
# The connector name is the file name without extension, e.g. booking-outbox.json -> "booking-outbox".
# Prerequisite: the service's Flyway migration has created the outbox table + publication (Phase 3).
#
# Usage:  ./infra/debezium/register-connectors.sh [connect-url]
set -euo pipefail

CONNECT_URL="${1:-${CONNECT_URL:-http://localhost:8083}}"
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/connectors"

for file in "$DIR"/*.json; do
  name="$(basename "$file" .json)"
  echo ">> ${name}"
  curl -fsS -X PUT -H "Content-Type: application/json" \
    --data @"$file" "${CONNECT_URL}/connectors/${name}/config" > /dev/null
  # A connector created a moment ago may answer 404 until its task starts.
  curl -fsS --retry 10 --retry-all-errors --retry-delay 1 "${CONNECT_URL}/connectors/${name}/status"
  echo
done
