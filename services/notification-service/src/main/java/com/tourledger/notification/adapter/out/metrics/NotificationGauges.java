package com.tourledger.notification.adapter.out.metrics;

import com.tourledger.observability.CachedSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

/**
 * {@code tourledger.notifications{status=PENDING|FAILED}} and {@code tourledger.notifications.pending.oldest.age}
 * (ADR-0019). PENDING that keeps growing, or an old PENDING, means the mail server is unreachable; FAILED &gt; 0
 * means a customer was never told about their booking.
 */
@Component
class NotificationGauges implements MeterBinder {

    record Snapshot(long pending, long failed, double oldestPendingSeconds) {
        static final Snapshot EMPTY = new Snapshot(0, 0, 0);
    }

    private final JdbcClient jdbc;

    NotificationGauges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        CachedSnapshot<Snapshot> snapshot = new CachedSnapshot<>(this::load, Duration.ofSeconds(10), Snapshot.EMPTY);
        Gauge.builder("tourledger.notifications", snapshot, s -> s.get().pending())
                .description("Notifications not sent yet, or given up on")
                .tag("status", "PENDING")
                .register(registry);
        Gauge.builder("tourledger.notifications", snapshot, s -> s.get().failed())
                .description("Notifications not sent yet, or given up on")
                .tag("status", "FAILED")
                .register(registry);
        Gauge.builder("tourledger.notifications.pending.oldest.age", snapshot, s -> s.get().oldestPendingSeconds())
                .description("Age of the oldest notification not sent yet")
                .baseUnit("seconds")
                .register(registry);
    }

    Snapshot load() {
        Map<String, Object> row = jdbc.sql("""
                        SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending,
                               count(*) FILTER (WHERE status = 'FAILED') AS failed,
                               coalesce(extract(epoch FROM now() - min(created_at) FILTER (WHERE status = 'PENDING')), 0)
                                   AS oldest
                          FROM notification WHERE status IN ('PENDING', 'FAILED')
                        """)
                .query().singleRow();
        return new Snapshot(((Number) row.get("pending")).longValue(), ((Number) row.get("failed")).longValue(),
                ((Number) row.get("oldest")).doubleValue());
    }
}
