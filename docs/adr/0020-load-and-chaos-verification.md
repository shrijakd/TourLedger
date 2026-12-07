# ADR-0020: Load and chaos verification: open-model k6, scripted faults, an invariant checker as the oracle

- **Status:** Accepted
- **Date:** 2026-12-07

## Context
Phases 2–6 claim four guarantees: no partial bookings, no lost events, no double charges or effects, and money that
balances. Integration tests prove them one failure at a time, in a single JVM, with WireMock and Testcontainers.
Phase 7 has to show they also hold for the running platform: six containers, Kafka, Debezium and Postgres, under
load, while a real process is killed. It also has to measure the non-functional targets in architecture §1.

There are two hard problems.
1. **How do we know nothing went wrong?** After 50,000 bookings and a crash, "the dashboard looked fine" proves
   nothing. A double charge is one row among 50,000.
2. **Where does it run?** The platform is about 12 JVMs. The development laptop cannot keep it in memory (see the
   [report](../performance-and-chaos.md#environment)).

## Decision
1. **An invariant checker is the test oracle** (`tools/invariant-checker`).
   - It reads all five service databases after a run, with each service's own role and plain JDBC. There are no
     cross-database joins: it compares in memory.
   - It asserts 15 invariants derived from the guarantees. The PSP simulator's table serves as the independent
     bank statement.
   - Each invariant is **safety** (must never be seen: a second capture, a lost acknowledged booking, a failed
     booking still holding a room) or **liveness** (must eventually hold: every booking final, ledger caught up,
     e-mails sent).
   - The checker snapshots every 5 s until nothing is left or the timeout runs out. The time this takes is reported
     as the convergence time.
   - The booking database is read first, so a booking that is final was settled before its downstream rows were
     read: read skew cannot fake a safety violation.
   - The checks are pure functions over a snapshot, unit-tested by breaking a healthy booking in one place per test.
2. **Runs are scoped by idempotency key.**
   - k6 sends `Idempotency-Key: <run-id>-<n>` and writes what the client was told into `<run-id>.expect`
     (accepted, unknown, rejected).
   - The database holds at most one booking per key, so `accepted ≤ found ≤ accepted + unknown` checks RPO 0 without
     shipping booking ids around. With 0 unknown the check is exact. Chaos runs retry for about 30 s, so that
     unknowns stay 0.
3. **Open-model load (k6 arrival-rate executors), with a realistic client.**
   - Bookings arrive at a fixed rate whatever the latency.
   - Each booking has three suppliers on a random date of a year-long load tour, so no single inventory row is hot.
   - On a timeout, 5xx or 429 the client retries with the same key: exactly what the idempotency design exists for.
   - Three scenarios:
     - `accept`: ramp to 1,000/s; p99 of the first attempt < 150 ms.
     - `saga`: 50/s with suppliers at 50–200 ms; time to CONFIRMED, client-side sample + database for all.
     - `steady`: background traffic for chaos.
4. **Chaos = one scripted fault per failure-matrix row, under steady traffic, then the checker.**
   - Faults: `docker kill` (SIGKILL, no graceful shutdown) of booking-service, payment-service, a broker or
     Connect; `docker pause` of Postgres; fault injection in the supplier and PSP simulators.
   - The script records the restart-to-healthy time and appends to `chaos-summary.csv`.
   - Exit code 0 only if every invariant holds.
5. **Containers built from the jars Maven tested.**
   - One layered Dockerfile for the services (`java-app.Dockerfile`, Boot `jarmode=tools` layers) and a plain one
     for tools.
   - Compose profiles: `apps` (services + connector registration), `tools` (k6, checker).
   - k6 and the checker run on the compose network.
6. **Laptop sizing is explicit (`load-tests/lean.env`).** Fixed heaps (Xms = Xmx), serial GC, container limits.
   The report states which limits were in force. Numbers from a starved machine are not presented as performance.

## Alternatives considered
| Option | Why not |
|---|---|
| Assert on metrics/dashboards (error rate, consumer lag) | Symptoms, not facts: a duplicate charge is not a 5xx. And metrics reset with a crash, while the tables don't. |
| Checker inside each service (an "audit" endpoint) | A service auditing itself shares its own bugs; cross-service invariants (PSP money vs booking outcome vs ledger) need all databases anyway. |
| Closed-model load (N VUs in a loop) | Coordinated omission: when the system slows, the generator slows with it and the tail latency disappears from the numbers. |
| Chaos Mesh / Toxiproxy / Pumba | Chaos Mesh needs Kubernetes (Phase 8 could adopt it). Toxiproxy needs a proxy in every connection path. For process death and pauses, `docker kill`/`pause` is the real thing, and the simulators already inject network-level faults (timeouts, lost responses) where they matter. |
| Gatling / JMeter / Locust | All fine. k6 is scriptable in JS, has arrival-rate executors and thresholds that fail CI, and is a 60 MB container. |
| Load through the gateway | It measures Keycloak and the per-customer rate limit (2/s by design) more than the booking path. The gateway has its own ITs; a gateway scenario with many tokens is a Phase 8 addition. |
| Single-broker "laptop mode" | It would fit the laptop, but replication, min ISR and broker failover are what is being verified. A smaller cluster would measure a different system. |

## Consequences
- ➕ "Zero lost or duplicated" is a command with an exit code, not a claim. It already found nothing wrong in a run
  where everything was starved at once (320/320, 26 replayed retries, 15/15 invariants), and it is reusable in CI.
- ➕ Running the real platform found a bug the ITs could not: the Debezium heartbeat failed the connector task about
  10 s after start (report F1). Fixed in the connector configs and the topic script.
- ➕ The same images and compose profiles are the starting point for Kubernetes (Phase 8).
- ➖ The headline throughput and latency numbers need a machine where Docker keeps ≥ 6 GB resident. On the
  development laptop they are pending (report, "Reproduce").
- ➖ The checker loads a run's rows into memory. That is fine up to a few hundred thousand bookings per run; beyond
  that it would stream per partition of booking ids.
- ➖ Inventory conservation and the trial balance are global, not per run. Data broken by hand outside a run fails
  every later check, which is the right default for an auditor.

## How to defend it
> "I don't trust dashboards to prove zero loss. After every run, a checker reads all five databases and asserts the
> invariants: every booking the client got a 202 for exists, the PSP captured at most once per booking, a confirmed
> booking is paid and confirmed at every supplier, a failed one holds nothing, inventory counters equal their holds,
> the ledger balances and has caught up, one e-mail per event. Safety rules may never fail, not even for a moment.
> Liveness rules must clear, and the time they take is my recovery time. Clients retry with the same idempotency
> key, so crashes test the idempotency design for real. Running the real platform found a Debezium heartbeat bug
> my integration tests could not see."
