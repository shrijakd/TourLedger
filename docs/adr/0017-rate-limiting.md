# ADR-0017: Rate limiting: Redis token buckets per customer at the gateway, failing open

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
A booking request is expensive:
- one saga;
- one hold call per supplier line (up to 200);
- a charge.

One agency's runaway script can hold supplier inventory for everybody and exhaust the suppliers' own rate limits,
which we share. Reads are cheap but unbounded. The gateway runs as several replicas, so in-memory counters would give
each replica its own limit.

## Decision
1. **Token bucket per caller, in Redis**, using Spring Cloud Gateway's `RequestRateLimiter` + `RedisRateLimiter`. A
   Lua script refills and takes tokens atomically in Redis, so all gateway replicas share one bucket per key.
2. **Key = the authenticated customer** (`customer:agency-42`, from the validated JWT). The client IP is only a
   fallback for anonymous requests. One agency cannot starve another, and agencies behind one NAT/proxy are not
   lumped together.
3. **Two budgets.**

   | Route | Default | Burst | Why |
   |---|---|---|---|
   | `POST /api/v1/bookings/**` (book, cancel) | 2 req/s | 10 | each one starts a saga, supplier calls and money movements |
   | everything else | 20 req/s | 40 | reads and admin queries are cheap |

   Values are properties (`tourledger.gateway.rate-limit.*`), so they can be tuned per environment without a build.
   Rejections are `429` with the `X-RateLimit-*` headers.
4. **Fail open.**
   - If Redis is down or slow, requests pass.
   - Redis timeouts are 250 ms, so a dead Redis costs milliseconds, not seconds.
   - The Redis health indicator is disabled for the probes: a Redis outage must not take the gateway out of the load
     balancer.

   The limiter protects capacity; it is not a security boundary (authentication is, ADR-0016).
5. **Redis is configured as a cache**: no persistence, `maxmemory` + `volatile-lru`. Buckets have TTLs; losing them
   resets everyone's budget, which is harmless.

## Alternatives considered
| Option | Why not |
|---|---|
| In-memory limiter (Bucket4j/Resilience4j) per replica | Effective limit = limit × replicas, and it changes with autoscaling. |
| Fail closed when Redis is down | Turns a cache outage into a full API outage for every customer. Overload protection still exists behind the gateway: bulkheads and circuit breakers on supplier calls (ADR-0011) and the saga's bounded parallelism. |
| Limit only by IP | Agencies behind one corporate proxy share a budget; one agency with many IPs gets many budgets. The token knows who the customer is. |
| Limit in each service | Each service would need Redis and the same key logic; requests that will be rejected still cost a hop. |
| Ingress/WAF limits only | Good for volumetric attacks by IP (use it too), but it doesn't know customers or which calls are expensive. |
| Sliding-window counters | More exact at window edges, but the token bucket's burst is what we want: an agency may book 10 tours at once, just not sustain it. |

## Consequences
- ➕ Tested with a real Redis:
  - a customer's 4th write within the burst is a 429;
  - another customer is unaffected;
  - reads have their own budget.

  With Redis unreachable, five writes in a row with burst 1 all pass, and readiness stays UP.
- ➖ While Redis is down, there is no rate limiting at all. Alert on Redis availability (Phase 6 dashboards). *Done in Phase 6: gauge `tourledger_gateway_rate_limiter_redis_up` (background PING) and alert `RateLimiterDisabled`, ADR-0019.*
- ➖ Unauthenticated requests are rejected by security before the limiter runs, so a flood of invalid tokens is only
  bounded by JWT validation cost (cheap, local) and the ingress limits.

## How to defend it
> "Every gateway replica shares token buckets in Redis, one per customer taken from the JWT, with a much tighter
> budget for booking writes because each starts a saga and supplier calls. If Redis dies the limiter fails open,
> because a rate limiter is capacity protection, not security. I'd rather lose throttling for a few minutes than
> return 500s to every customer. The tests prove both: a 429 after the burst, and all requests passing with Redis
> unreachable."
