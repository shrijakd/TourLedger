package com.tourledger.observability;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class CachedSnapshotTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-06T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };

    @Test
    void queriesAtMostOncePerMaxAge() {
        AtomicInteger calls = new AtomicInteger();
        CachedSnapshot<Integer> snapshot = new CachedSnapshot<>(calls::incrementAndGet, Duration.ofSeconds(10), 0, clock);

        assertThat(snapshot.get()).isEqualTo(1);
        assertThat(snapshot.get()).isEqualTo(1);
        now.set(now.get().plusSeconds(9));
        assertThat(snapshot.get()).isEqualTo(1);
        now.set(now.get().plusSeconds(1));
        assertThat(snapshot.get()).isEqualTo(2);
        assertThat(calls).hasValue(2);
    }

    @Test
    void keepsTheLastGoodValueWhenTheQueryFails() {
        AtomicInteger calls = new AtomicInteger();
        CachedSnapshot<Integer> snapshot = new CachedSnapshot<>(() -> {
            if (calls.incrementAndGet() > 1) {
                throw new IllegalStateException("database down");
            }
            return 42;
        }, Duration.ofSeconds(10), -1, clock);

        assertThat(snapshot.get()).isEqualTo(42);
        now.set(now.get().plusSeconds(11));
        assertThat(snapshot.get()).isEqualTo(42);
        assertThat(snapshot.get()).isEqualTo(42);
        assertThat(calls).as("no retry on every scrape after a failure").hasValue(2);
    }

    @Test
    void returnsTheFallbackBeforeTheFirstSuccess() {
        CachedSnapshot<Integer> snapshot = new CachedSnapshot<>(() -> {
            throw new IllegalStateException("database down");
        }, Duration.ofSeconds(10), -1, clock);

        assertThat(snapshot.get()).isEqualTo(-1);
    }
}
