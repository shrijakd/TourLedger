# Performance and chaos report (Phase 7)

How TourLedger is load-tested and broken on purpose, what has been measured so far, and what is still to be measured.
The tooling is described in [load-tests/README.md](../load-tests/README.md), the decisions in
[ADR-0020](adr/0020-load-and-chaos-verification.md).

> **Honesty note.** Every number below was measured. The headline targets (1,000 bookings/s, p99 accept latency,
> p99 saga time, recovery time) have **not been measured yet**. The development laptop cannot hold the whole platform
> in memory (see [Environment](#environment)). They are marked *pending*. The command that produces each of them is
> listed in [Reproduce](#reproduce).

## Summary

| Target ([architecture §1](architecture.md#1-goals-guarantees-and-non-goals)) | Status | Evidence |
|---|---|---|
| ≥ 1,000 bookings/s accepted | ⏳ pending | needs ≥ 6 GB resident for Docker |
| p99 accept latency < 150 ms at 1,000/s | ⏳ pending | same run (`run-load.sh accept`) |
| p99 saga completion < 2 s, suppliers at 50–200 ms | ⏳ pending | one idle booking: **1.85 s** (see F3) |
| 0 lost or duplicated bookings/charges under chaos | ✅ 1 run, 🔁 suite pending | run `smoke1` below: 320/320, 15/15 invariants |
| RPO 0 for acknowledged requests | ✅ 1 run | 320 acknowledged, 320 found, 0 unknown |
| Recovery after a service crash < 60 s, saga resumes | ⏳ pending | `chaos/run-experiment.sh kill-booking` |

## Environment

All runs were made on the development laptop, with the whole platform in Docker Desktop (WSL 2).

| | |
|---|---|
| Host | 12 logical CPUs, 7.4 GB RAM, Windows 11; about 1.6 GB free while Docker is stopped (editor, browser, …) |
| Docker VM | 3.6 GB RAM + 1 GB swap |
| Platform | 3 Kafka brokers (KRaft), Schema Registry, Kafka Connect + Debezium, Postgres, the 5 back-end services; sizes from `load-tests/lean.env` |
| Load generator | k6 1.4.2 inside the Docker network (not through Docker Desktop's port proxy) |

Measured footprint of the idle platform (`docker stats`, lean sizes):

| Container | Memory | | Container | Memory |
|---|---|---|---|---|
| kafka-1 / 2 / 3 | 277 / 352 / 246 MB | | booking-service | 197 MB |
| kafka-connect | 466 MB | | payment-service | 266 MB |
| schema-registry | 200 MB | | ledger-service | 232 MB |
| postgres | 86 MB | | notification-service | 244 MB |
| supplier-service | 88 MB | | **total** | **≈ 2.45 GB** |

**Consequence.** The host can keep only about 1.6–1.8 GB of the VM in RAM. With the platform up and idle, Windows
paged 300–7,600 pages/s, the VM's swap was 97% used and the host CPU sat at 60–90%. Under load the JVM heaps grew
and k6 started more virtual users, and the VM was starved: Kafka consumers lost their group coordinator for 330 s.
After about 25 minutes Docker Desktop's VM stopped. **No throughput or latency figure from this machine says
anything about the design**, so none is reported as one. The runs that did happen still checked correctness, and
correctness does not depend on hardware.

## Results

### Run `smoke1`: an involuntary chaos experiment (host memory starvation)

The first k6 run (`SCENARIO=accept`, 50 bookings/s for 15 s) started just as the VM ran out of memory. It became a
chaos test of the worst kind: every component starved at once, unpredictably.

| What the client saw (k6) | |
|---|---|
| bookings accepted (202) | **320** |
| rejected (4xx) / gave up (unknown) | 0 / 0 |
| iterations k6 could not start (VUs exhausted) | 317 |
| HTTP attempts failed (10 s timeout) and retried with the same key | 209 of 529 (39.4%) |
| retries answered with the existing booking (`Idempotent-Replayed: true`) | **26** |
| first-attempt latency | p50 9.1 s, p99 10.0 s (timeouts) |

When the VM recovered, every saga resumed from where it had stopped. Then `invariant-checker --run-id smoke1` ran:

| What the databases say (invariant checker) | |
|---|---|
| bookings found for the run | **320** (= accepted: RPO 0, no duplicate from 26 replayed retries) |
| outcome | 320 CONFIRMED, 0 FAILED |
| saga completion (request → CONFIRMED) | p50 235 s, p99 272 s, max 280 s (starvation, not the design) |
| payments | 320, one per booking; PSP captures: exactly one per booking |
| ledger | captured + confirmed entry per booking; trial balance 0 |
| supplier inventory | counters equal the sum of their holds |
| e-mails | one "received" and one "confirmed" per booking, all sent |
| verdict | **PASS: 15/15 invariants** |

The whole database (331 bookings, including the smoke tests before it) passes all 15 invariants as well.

### Findings

**F1: Debezium stopped publishing ~10 s after start (fixed).** The first time the containerised platform ran, the
`booking-outbox` connector's task went to `FAILED`:
`A __debezium-heartbeat.cdc.booking of type 'Struct{…}' requires a delegate.converter.type`.
- Every connector sends a heartbeat every 10 s (ADR-0002: it moves the replication slot while the outbox is quiet).
- `BinaryDataConverter` passes our Avro bytes through, but it cannot serialize the heartbeat's `Struct`. Debezium's
  error tolerance is `none`, so the task died. From then on no booking event left the outbox until someone restarted
  the connector. Bookings stayed `CHARGE_REQUESTED`.
- The heartbeat topic could not be created either: brokers have topic auto-creation off.
- **Why the tests missed it.** `OutboxDebeziumE2E` registers the same JSON, but it finishes in under 10 s, and its
  Testcontainers broker auto-creates topics. The bug only shows on a platform that runs longer than one heartbeat.
- **Fix.** `value.converter.delegate.converter.type` (JSON, for non-binary records) in the three connector configs.
  The heartbeat topics are created by `infra/kafka/create-topics.sh` like every other topic, not by Connect: topic
  creation by Connect would also let a typo in the outbox `topic` column create a topic.

**F2: memory, not CPU, is the first limit on a laptop.** The idle platform needs about 2.45 GB resident. Under load,
two things grow and tip the host into paging: JVMs expanding their heaps towards their maximum, and k6 adding VUs
once responses slow down. `lean.env` pins every heap (`Xms = Xmx`, serial GC), caps the service containers (320 MB,
booking 448 MB), and k6 runs in a 384 MB container. Kafka needs a 256 MB heap: at 128 and 192 MB the brokers died
with `OutOfMemoryError` while recovering about 250 partition replicas each.

**F3: the saga latency budget is dominated by two CDC hops.** One booking on the idle containerised platform took
**1.85 s** from `POST` to `CONFIRMED`, with suppliers at 20–80 ms. The path has two outbox → Debezium → Kafka hops
(`ChargeCustomer`, `PaymentCaptured`). In the booking-service log, 1.34 s passed between "charging" and "applied
Captured". The first knob to measure is Debezium's `poll.interval.ms` (500 ms by default). Do that once the target
run is possible: tune from measurements, not before.

**F4: load is generated inside the Docker network.** From the host, one in a few POSTs through Docker Desktop's port
proxy hung for 30 s while the same request inside the network took 0.16 s. k6 and the checker run as containers on
the compose network.

## Method

- **Open model.** Arrival-rate executors keep sending bookings at the target rate when the system slows down, like
  real customers. A closed model (N users in a loop) slows its own arrivals and hides queueing.
- **Realistic bookings.** Every booking has three suppliers (hotel, museum, train) on a random 2027 date of a load
  tour created in `setup()`. The load spreads over about 1,100 inventory rows. The seeded five-day demo tour would
  sell out and turn the test into a compensation test.
- **Realistic clients.** On a timeout, 5xx or 429 the client retries with the **same `Idempotency-Key`**, using
  jittered backoff (5 attempts; 10 in chaos runs, about 30 s). A request that was committed but whose answer was
  lost comes back as the same booking.
- **Runs are scoped by key.** Keys are `<run-id>-<n>`. The checker selects a run's bookings by that prefix and
  compares them with what k6 was told (`<run-id>.expect`): accepted ≤ found ≤ accepted + unknown. With 0 unknown,
  that is exact.
- **The invariant checker is the oracle**, not dashboards ([ADR-0020](adr/0020-load-and-chaos-verification.md)). It
  reads all five service databases. The PSP simulator's table serves as the bank statement.

  | Invariant | Kind | Guarantee |
  |---|---|---|
  | acknowledged-bookings-exist | safety | G2, RPO 0 |
  | confirmed-is-paid-and-held: captured once, every supplier hold `CONFIRMED` with the same quantity | safety | G1 |
  | failed-holds-nothing: no hold, no money | safety | G1 |
  | one-charge-per-booking (PSP captures ≤ 1) | safety | G3 |
  | money-matches-outcome: PSP captures − refunds = sell price / 0 / sell − refund | safety | G3, G4 |
  | no-orphan-psp-transactions: money moved that no payment or refund asked for | safety | G3 |
  | inventory-conserved: counters = Σ holds (global) | safety | G1 |
  | ledger-balances: trial balance 0 per currency (global) | safety | G4 |
  | ledger-no-duplicates · no-duplicate-notifications | safety | G3 |
  | every-booking-final · no-money-in-doubt · ledger-caught-up · customer-notified · no-parked-dead-letters | liveness | all |

  - Safety violations must never appear, not even transiently. Liveness violations must clear.
  - The checker snapshots every 5 s until nothing is left or its timeout runs out. The time this takes is the
    run's **convergence time**.
  - The booking database is read first, so cross-database read skew cannot produce a false safety violation (see
    `Snapshot`).
- **Saga time from the database**, not only from the client. For every `CONFIRMED` booking the checker computes
  `updated_at − created_at`: the confirmation is the booking's last write. The `saga` scenario also polls a 20%
  sample from the client side.

### Chaos experiments

`load-tests/chaos/run-experiment.sh <experiment>` runs one experiment:
1. Steady traffic starts (default 30 bookings/s for 3 min).
2. At 45 s, one fault is injected, for 20 s.
3. Recovery: the script measures how long it takes until the container is healthy again.
4. The checker runs.

`run-all.sh` runs all seven.

| Experiment | Failure-matrix row ([§7](architecture.md#7-failure-matrix)) | Expected |
|---|---|---|
| `kill-booking` | booking-service crashes mid-step / after commit | sagas resume from the DB; no lost booking; holds re-sent with the same key |
| `kill-payment` | payment-service crashes between commit and PSP call | due `PENDING` payments resumed; unknown outcomes looked up; one capture |
| `kill-broker` | 1 Kafka broker dies | RF 3 / min ISR 2: producers and consumers continue |
| `kill-connect` | Debezium/Connect down | outbox waits in Postgres, resumes from the slot; duplicates absorbed |
| `pause-postgres` | Postgres down | 5xx/timeouts, clients retry with the same key; nothing acknowledged unstored |
| `flaky-suppliers` | supplier timeouts, lost responses | unknown ≠ failure; holds retried with the same key; no orphan hold |
| `flaky-psp` | PSP timeout / lost response | charge looked up by key, never repeated; no double charge |

The other rows (poison messages, DLT and replay, Redis, Keycloak, SMTP, unbalanced journal entries, the last-room
race) are covered by the integration tests of Phases 3–6, which inject them more precisely than a container kill can.

## Reproduce

Needs Docker with **≥ 6 GB that the host can keep resident** (a 16 GB machine). Or run the manual GitHub Actions
workflow **Load and chaos** (`.github/workflows/load-test.yml`, [ADR-0021](adr/0021-kubernetes-deployment-and-ci-cd.md)):
- it runs this exact suite at full-size heaps;
- it uploads `load-tests/results/` as an artifact;
- it puts the pass/fail lines in the run summary.

```bash
./mvnw -DskipTests package                                          # jars → images
docker compose --env-file load-tests/lean.env --profile apps --profile tools build
docker compose --env-file load-tests/lean.env --profile apps up -d \
  booking-service supplier-service payment-service ledger-service notification-service debezium-init

./load-tests/run-load.sh accept 1000 60s      # targets 1 and 2  (k6 thresholds + invariants)
./load-tests/run-load.sh saga 50 3m           # target 3         (suppliers at 50–200 ms)
./load-tests/chaos/run-all.sh 30 3m           # targets 4–6      (load-tests/results/chaos-summary.csv)
```

With more memory, drop `--env-file load-tests/lean.env` to get the default heaps. Results to fill in:

| Run | accepted/s | p99 accept | p99 saga | invariants | recovery | converged after |
|---|---|---|---|---|---|---|
| accept 1000/s × 60 s | | | | | – | |
| saga 50/s × 3 min | | | | | – | |
| kill-booking · kill-payment · kill-broker · kill-connect | – | – | – | | | |
| pause-postgres · flaky-suppliers · flaky-psp | – | – | – | | – | |
