package com.tourledger.gateway.ratelimit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code tourledger.gateway.rate_limiter.redis.up}: 1 if Redis answers a PING within 500 ms, else 0 (ADR-0017,
 * ADR-0019). The limiter fails open, so a Redis outage is invisible to customers, which is the point, and to
 * operators, which is the problem: it means rate limiting is off. The gauge is what the {@code RateLimiterDisabled}
 * alert watches. Redis health stays out of readiness on purpose.
 *
 * <p>Pinged in the background, never on the scrape (a scrape must not wait on Redis).
 */
@Component
@EnableScheduling
class RedisAvailability {

    private static final Logger log = LoggerFactory.getLogger(RedisAvailability.class);

    private final ReactiveRedisConnectionFactory redis;
    private final AtomicInteger up = new AtomicInteger(1);

    RedisAvailability(ReactiveRedisConnectionFactory redis, MeterRegistry meters) {
        this.redis = redis;
        Gauge.builder("tourledger.gateway.rate_limiter.redis.up", up, AtomicInteger::get)
                .description("1 if the rate limiter's Redis answers, 0 if requests pass unthrottled (fail open)")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${tourledger.gateway.redis-probe-interval:10s}")
    void probe() {
        int now = Mono.usingWhen(Mono.fromSupplier(redis::getReactiveConnection), c -> c.ping(), c -> c.closeLater())
                .map(pong -> 1)
                .timeout(Duration.ofMillis(500))
                .onErrorReturn(0)
                .defaultIfEmpty(0)
                .block();
        if (up.getAndSet(now) != now) {
            log.warn("rate limiter Redis is {}", now == 1 ? "back: rate limiting active" : "DOWN: rate limiting is OFF (fail open)");
        }
    }
}
