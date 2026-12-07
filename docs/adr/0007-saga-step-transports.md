# ADR-0007: Sync HTTP to suppliers, async Kafka to payments, 202-Accepted booking API

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
The saga talks to two kinds of participants:
- **Suppliers**: in reality external, synchronous HTTP/SOAP APIs with unpredictable latency and outages.
- **payment-service**: our own service, which must never miss a charge or refund instruction.

The client also needs an answer, but a booking may take seconds (many suppliers, retries).

## Decision
1. **booking → supplier-service: synchronous HTTP**, wrapped in Resilience4j:
   **timeout** (per supplier type) → **retry** (bounded, exponential backoff + jitter, same idempotency key) →
   **circuit breaker** (per supplier type) → **bulkhead** (per supplier type).
   Every call carries `Idempotency-Key: <sagaId>:<lineId>:<action>`.
2. **booking → payment-service: async command via outbox → Kafka**; reply via `payment.events`.
3. **Client API: `POST /bookings` returns `202 Accepted` + `Location`** immediately after the booking, saga and
   outbox row are committed. The client polls `GET /bookings/{id}` or receives a notification.

## Rationale
- Circuit breakers belong where a slow dependency can exhaust our resources, which is the synchronous supplier calls.
  A bulkhead per supplier type means a slow coach operator can't starve hotel calls.
- A payment instruction must survive payment-service being down. Through the outbox it is durable from the moment
  the saga decides to charge, and it is executed when the service recovers. A synchronous call would need its own
  retry-and-persist machinery to reach the same guarantee.
- 202 decouples acceptance throughput (DB insert speed) from completion latency (supplier speed). This is how real
  booking engines and payment APIs behave, and it is the honest way to reach 1,000 req/s. Phase 7 reports
  **both** acceptance throughput and end-to-end saga latency.

## Alternatives considered
| Option | Why not |
|---|---|
| Everything over Kafka (supplier commands too) | supplier-service would be a Kafka consumer, which is unrealistic for external suppliers, and circuit breakers would have nothing to protect. |
| Everything sync HTTP (payment too) | A payment call that times out after the charge succeeded needs the same "unknown outcome" handling, plus the request isn't durable if booking-service crashes. Kafka + outbox gives durability for free. |
| Synchronous `POST /bookings` returning 201 when confirmed | Ties up a connection for seconds, client timeouts become ambiguous ("did it book?"), and throughput is bounded by supplier latency. |

## Consequences
- ➕ Each mechanism is used where it fits: circuit breakers for external sync dependencies, durable messaging for internal commands.
- ➕ High acceptance throughput; the client never has an ambiguous timeout.
- ➖ Clients must handle an async result (polling / webhook / notification).
- ➖ Two transport styles to understand, test and trace (mitigated by end-to-end tracing).

## How to defend it
> "Suppliers in real life are synchronous third-party APIs, so that hop is HTTP with timeout, retry, circuit
> breaker and bulkhead per supplier type, and an idempotency key on every call. Payment is ours and must never miss
> an instruction, so the saga sends it as a command through the outbox. It's durable even if payment-service is
> down. The client gets 202 Accepted, because holding a connection open across 20 supplier calls is fragile."
