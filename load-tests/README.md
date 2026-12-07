# Load and chaos tests

k6 scenarios, chaos experiments and the invariant checker that decides whether a run passed. Why it is built this
way: [ADR-0020](../docs/adr/0020-load-and-chaos-verification.md). Results: [the report](../docs/performance-and-chaos.md).

```
load-tests/
├── k6/bookings.js          scenarios: accept (throughput, accept latency), saga (time to CONFIRMED), steady (chaos traffic)
├── k6/lib/tourledger.js    load tour, booking body, client that retries with the same Idempotency-Key
├── run-load.sh             k6 scenario + invariant checker on one run id
├── chaos/run-experiment.sh steady traffic + one fault + recovery + checker
├── chaos/run-all.sh        the seven experiments in a row
├── lean.env                heap and container sizes that fit a laptop
└── results/                (git-ignored) k6 summaries, .expect files, checker reports, chaos-summary.csv
```

## 1. Start the platform with the services

Docker needs about 6 GB that the host can keep in RAM: the idle platform alone uses ~2.5 GB.

```bash
./mvnw -DskipTests package                                   # the images are built from these jars
docker compose --env-file load-tests/lean.env --profile apps --profile tools build
docker compose --env-file load-tests/lean.env --profile apps up -d \
  booking-service supplier-service payment-service ledger-service notification-service debezium-init
curl -s localhost:8083/connectors/booking-outbox/status      # RUNNING, task RUNNING
```

`debezium-init` registers the three outbox connectors once the services' migrations have created the outbox tables.
Keycloak, Mailpit, Kafka UI and the gateway are not needed for these tests: k6 calls booking-service directly. The
gateway's per-customer limit of 2 bookings/s is a feature, not something to load-test through.

## 2. Performance

```bash
./load-tests/run-load.sh accept 1000 60s    # ramp 30 s to 1000/s, hold 60 s.  Pass: p99 first attempt < 150 ms, < 1% errors
./load-tests/run-load.sh saga 50 3m         # suppliers at 50–200 ms.          Pass: p99 time to CONFIRMED < 2 s
```

Either script exits 0 only if the k6 thresholds pass **and** every invariant holds once the run has settled.

The scripts use `lean.env` by default. On a machine with 16 GB or more, run them with `ENV_FILE=` (empty) to get
the full-size heaps and memory limits, and start compose without `--env-file`. The manual GitHub Actions workflow
`.github/workflows/load-test.yml` does exactly that.

Useful k6 variables (`docker compose run --rm -e NAME=value k6 run /load-tests/k6/bookings.js`):
- `SCENARIO`, `RATE`, `DURATION`, `RAMP`, `MAX_VUS`, `RUN_ID`;
- `MAX_ATTEMPTS` (retries per booking);
- `SUPPLIER_LATENCY=50-200`;
- `POLL_SHARE` (share of bookings polled until final), `POLL_EVERY_MS`.

## 3. Chaos

```bash
./load-tests/chaos/run-experiment.sh kill-booking 30 3m      # one experiment
./load-tests/chaos/run-all.sh 30 3m                          # all seven; summary in results/chaos-summary.csv
```

| Experiment | Fault (at 45 s, for 20 s; `FAULT_AT`, `FAULT_FOR`) |
|---|---|
| `kill-booking`, `kill-payment` | `docker kill` (SIGKILL) the service, then start it again |
| `kill-broker` | `docker kill tourledger-kafka-2` |
| `kill-connect` | `docker kill` Kafka Connect / Debezium |
| `pause-postgres` | `docker pause` Postgres (frozen, connections hang) |
| `flaky-suppliers` | 30% errors, 5% timeouts, 10% lost responses |
| `flaky-psp` | 30% errors, 30% lost responses (charged, answer lost), 200 ms latency |

## 4. The invariant checker on its own

```bash
docker compose --profile tools run --rm invariant-checker --run-id <run-id> --timeout 5m
docker compose --profile tools run --rm invariant-checker            # every booking in the databases
```

It prints bookings per status, the accept rate, saga completion percentiles (from the database), then OK/FAIL per
invariant. It writes `results/<run-id>.invariants.json`. Exit codes: 0 = all hold, 1 = violations, 2 = error.
Database host and credentials: `CHECKER_DB_HOST`, `CHECKER_DB_PORT`, `CHECKER_<SERVICE>_USER/PASSWORD`.
