package com.tourledger.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A value computed by a (database) query, recomputed at most once per {@code maxAge}, for gauges. Prometheus may
 * scrape every few seconds from several replicas of Prometheus; the query must not follow that rate.
 *
 * <p>If the query fails, the last good value is kept and the failure logged; the gauge goes stale rather than to
 * zero, because a gauge that drops to zero when the database blips would hide exactly the problem it reports.
 * Before the first success, {@link #get()} returns {@code fallback}.
 */
public final class CachedSnapshot<T> implements Supplier<T> {

    private static final Logger log = LoggerFactory.getLogger(CachedSnapshot.class);

    private final Supplier<T> query;
    private final Duration maxAge;
    private final Clock clock;
    private volatile T value;
    private volatile Instant loadedAt = Instant.MIN;

    public CachedSnapshot(Supplier<T> query, Duration maxAge, T fallback, Clock clock) {
        this.query = Objects.requireNonNull(query);
        this.maxAge = Objects.requireNonNull(maxAge);
        this.value = Objects.requireNonNull(fallback);
        this.clock = Objects.requireNonNull(clock);
    }

    public CachedSnapshot(Supplier<T> query, Duration maxAge, T fallback) {
        this(query, maxAge, fallback, Clock.systemUTC());
    }

    @Override
    public T get() {
        Instant now = clock.instant();
        if (loadedAt.plus(maxAge).isAfter(now)) {
            return value;
        }
        synchronized (this) {
            if (loadedAt.plus(maxAge).isAfter(now)) {
                return value;
            }
            try {
                value = Objects.requireNonNull(query.get());
            } catch (RuntimeException e) {
                log.warn("gauge query failed, keeping the last value: {}", e.toString());
            }
            loadedAt = now;   // also after a failure: do not hammer a struggling database on every scrape
            return value;
        }
    }
}
