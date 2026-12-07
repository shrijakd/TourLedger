# ADR-0019: Observability: one trace per booking across the outbox, business metrics, symptom-based alerts

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
A booking crosses six services, two databases' outboxes, Kafka (with retry topics and DLTs), virtual-thread pools
and pollers. When a customer says "my booking has been pending for ten minutes", we need answers fast:

- **Where is it?** Which service, which step, waiting on whom.
- **Is it only this one?** Or are bookings, payments or ledger entries piling up everywhere.
- **Is money affected?** A charge with an unknown outcome, a ledger that disagrees with the PSP.

Logs alone don't answer that. Each service logs its own part, and the asynchronous hops break the call stack. The
outbox is the hardest hop: the service writes a row and Debezium publishes it later from another process. No
instrumentation library can follow that on its own.

## Decision
1. **Micrometer Observation API with the OpenTelemetry bridge, in a shared starter (`libs/observability`).**
   - One `Observation` gives a span and a timer, so traces and metrics never disagree about what was measured.
   - The starter sets the platform defaults (sampling, OTLP endpoint, histograms, common tags, Kafka observation,
     log pattern) as lowest-precedence properties. Any service or environment can override them.
2. **The trace crosses the outbox explicitly.**
   - `OutboxWriter` writes the current W3C `traceparent`/`tracestate` into the outbox row, through the same
     `Propagator` HTTP uses.
   - Debezium's EventRouter copies both columns into Kafka headers.
   - Spring Kafka's listener observation continues the trace from them.
3. **Context follows the work across threads.**
   - The saga executor and the parallel supplier-call pool are wrapped with `ContextExecutorService`
     (`TracingExecutors`).
   - Boot's executor (payment's after-commit `@Async` kick) gets a `ContextPropagatingTaskDecorator`.
   - The result is one trace for one booking: gateway → booking request → saga run → supplier calls → `ChargeCustomer`
     → payment listener → PSP call → `PaymentCaptured` → booking listener → confirm → `BookingConfirmed` → ledger and
     notification.
4. **Sample everything in the services, decide in the collector.**
   - Services export 100% over OTLP to an OpenTelemetry Collector.
   - The collector tail-samples: every trace with an error, every trace slower than 1 s, and a configurable share of
     the rest (`TRACE_SAMPLE_PERCENT`: 100 locally, around 10 in production).
   - Tempo stores the traces. Its metrics generator writes the service graph and span metrics into Prometheus.
5. **Metrics are about the business first, and are bounded.**

   | Metric | What it answers |
   |---|---|
   | `tourledger.saga.step{step,result}` (observation) | latency per saga step |
   | `tourledger.saga.outcomes{outcome,reason}` | completed / compensated (why) / cancelled / parked |
   | `tourledger.saga.duration{outcome}` | **booking SLO**: request → final answer, buckets at 5/10/30/60/120/300 s |
   | `tourledger.sagas{status}`, `.oldest.pending.age`, `.overdue` | backlog, longest-waiting customer, stalled runners |
   | `tourledger.psp.calls{operation,outcome}` (observation) | PSP health as we see it, incl. `outcome="unknown"` |
   | `tourledger.payments.pending{kind}`, `.oldest.age` | money whose fate we don't know yet |
   | `tourledger.ledger.events{event,result}` | facts booked vs duplicates recognised |
   | `tourledger.ledger.reconciliation.discrepancies`, `.age` | ledger vs PSP; did the daily check run at all |
   | `tourledger.notifications.send{type,outcome}`, `tourledger.notifications{status}` | customers told, or not |
   | `tourledger.dead_letters.parked` (every consumer) | events that have not taken effect yet |
   | `tourledger.gateway.rate_limiter.redis.up` | is rate limiting actually on (it fails open) |

   - **Cardinality rule.** Tags are fixed sets only: statuses, outcomes, reason codes, URI templates. Booking, saga,
     payment and notification ids are **span attributes**, never metric tags. A metric with one series per booking
     would take Prometheus down.
   - **Counters count facts**, so they increment after commit (`AfterCommit`). A transaction that rolls back, for
     example a fenced saga runner, counted nothing.
   - **State comes from the database, not from memory.** Gauges are computed from the tables (`CachedSnapshot`, at
     most one query per 10 s per instance). They survive restarts, and every replica reports the same truth, so
     queries use `max`, not `sum`.
   - **Histograms, not client-side percentiles.** HTTP, Kafka and all `tourledger.*` timers publish buckets, because
     percentiles cannot be averaged across instances and buckets can. Buckets carry **exemplars** (trace ids):
     Grafana jumps from a slow point on the latency graph to that request's trace.
6. **Alerts on symptoms, not on causes.**
   - Page:
     - saga in NEEDS_ATTENTION;
     - a customer waiting more than 5 min;
     - saga runners stalled;
     - a payment with an unknown outcome for more than 5 min;
     - reconciliation discrepancies;
     - a service down;
     - 5xx above 5%.
   - Ticket:
     - parked dead letters;
     - failed notifications;
     - no reconciliation for 26 h;
     - the booking SLO burning (more than 5% of bookings slower than 60 s);
     - rate limiting off: the gateway's Redis is unreachable and the limiter fails open
       (`tourledger_gateway_rate_limiter_redis_up`, a background PING; promised in ADR-0017).
   - Every rule says what is at risk and where to look (`infra/observability/prometheus/alerts.yml`).
7. **Correlation id on spans and in logs.**
   - The gateway's `X-Correlation-Id` (ADR-0016) becomes the span attribute `correlation.id`, so support can find a
     ticket's trace in Tempo.
   - It also goes into the MDC.
   - Every log line carries `[traceId,spanId,correlationId]`.
8. **Pollers are not traced; the work they pick up is.** One trace per idle poll every second would bury the real
   ones, so `tasks.scheduled.execution` observations are off. A saga run is its own observation
   (`tourledger.saga.run`) whoever started it.
9. **Local stack: `docker compose --profile observability up -d`.**
   - OTel Collector 0.166, Tempo 2.10, Prometheus 3.16 (exemplar storage, remote-write receiver for Tempo),
     Grafana 12.4.
   - Grafana comes provisioned with data sources, trace↔metric links, the service map and the "TourLedger – Overview"
     dashboard.
   - Prometheus scrapes the services on the host. Kubernetes (Phase 8) replaces that with ServiceMonitors.

## Alternatives considered
| Option | Why not |
|---|---|
| OpenTelemetry Java agent (the Phase 1 plan) | Zero code, many auto-instrumentations (JDBC included), but it cannot follow the outbox hop either: the publisher is Debezium, not our code. It is also a second instrumentation model next to Micrometer metrics, and the agent has to be added to every image and test JVM. The bridge is Boot-native and runs in the ITs, which assert the trace. JDBC spans can be added with `datasource-micrometer` if needed. |
| Head sampling in the services (e.g. 10%) | Decides before anything happened: 90% of the failed bookings would have no trace. Tail sampling keeps all errors and slow traces. |
| Jaeger / Zipkin | Both fine. Tempo only needs object storage (no Elasticsearch/Cassandra), integrates natively with Grafana (exemplars, service map, traces↔metrics), and speaks OTLP. The collector keeps the choice reversible. |
| Client-side percentiles (`publishPercentiles`) | Cannot be aggregated across instances; the p99 of three p99s is meaningless. Histograms can. |
| In-memory gauges (`AtomicInteger` updated by the code) | Reset on restart, differ per replica, and drift when a code path forgets to update them. The table is the truth. |
| Ids as metric tags ("saga duration per booking") | Unbounded cardinality; that is what traces are for. |
| Alert on CPU, heap, consumer lag | Causes, not symptoms: they page when nothing is wrong and stay quiet when a customer waits. Kept for dashboards, not for paging. |
| Loki for logs | The next step: JSON logs with trace ids to Loki, "logs for this trace" from Tempo. Left out to keep the laptop stack small; the trace id is already in every log line. |

## Consequences
- ➕ Proven in tests, not only on dashboards:
  - booking IT: a `traceparent` sent with the request appears on `BookingRequested` (request thread),
    `ChargeCustomer` (saga executor) and `BookingConfirmed`. The last one is written in the run kicked by a Kafka
    reply that carried the trace back in.
  - payment IT: a command's trace continues through the listener, the after-commit kick and the PSP call into
    `PaymentCaptured`.
  - gateway IT: the trace continues to the backend with a gateway span as parent.
  - every service IT scrapes `/actuator/prometheus` for its business metrics.
- ➕ Smoke-tested against the real stack:
  - a running service's span reaches Tempo through the collector, with its parent and `correlation.id`;
  - Prometheus scrapes it and stores exemplars;
  - Grafana provisioning loads; promtool validates the 12 rules; `otelcol validate` passes.
- ➕ Found and fixed on the way:
  - **New payments were raced by the recovery poller.** A new payment was due immediately, so the 200 ms poller and
    the after-commit kick competed for every new payment, and a poller win lost the command's trace. New work now
    has a **kick grace** (5 s) before the poller may take it. The kick may claim never-attempted work early, and the
    first claim still wins atomically.
  - **Prometheus refused the dead-letter replay template's metrics.** It used Spring Kafka's legacy timer (different
    tag keys from the observed templates). It is observed now too, so replays appear in the failing message's trace.
- ➖ Work queued in a table and picked up later starts a new trace, unless the after-commit kick handled it:
  - a saga resumed by the poller;
  - a notification sent by the dispatcher;
  - a payment retried after an unknown outcome.

  Storing the `traceparent` on the work row and using **span links** would connect them; that is the next
  refinement.
- ➖ Gauges cost one small query per 10 s per instance (indexed, aggregate only).
- ➖ `/actuator/prometheus` is unauthenticated on the gateway (Prometheus has no Keycloak token). It contains no
  customer data, and the ingress only routes `/api/**` (Phase 8). The other actuator endpoints stay ops-only.
- ➖ 100% export from the services costs some network and CPU at high load; Phase 7 measures it. The collector's
  `memory_limiter` protects the collector itself.

## How to defend it
> "The outbox breaks the call stack, so I carry the trace explicitly: the outbox row stores the W3C traceparent,
> Debezium turns it into a Kafka header, and the consumer continues the trace. Executors hand the context over to
> their threads. The result is one trace per booking across six services, and an integration test proves it. Metrics
> are business-first and bounded: ids live on spans, never on metric tags. Counters only count committed facts.
> State gauges are read from the database so every replica tells the same truth. Histograms carry exemplars, so a
> latency spike is one click from its trace. I alert on what customers and finance feel: a parked saga, a payment
> whose outcome is unknown, a reconciliation discrepancy. Not on CPU."
