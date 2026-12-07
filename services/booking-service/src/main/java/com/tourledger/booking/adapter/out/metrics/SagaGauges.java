package com.tourledger.booking.adapter.out.metrics;

import com.tourledger.booking.application.saga.SagaStatus;
import com.tourledger.observability.CachedSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Saga state the counters cannot tell, read from {@code saga_instance} (at most every 10 s, see
 * {@link CachedSnapshot}). Every series exists from the start (zero, not absent), so alerts and dashboards never
 * have to guess whether "no data" means "none" or "broken".
 *
 * <ul>
 *   <li>{@code tourledger.sagas{status}}: sagas per non-final status. NEEDS_ATTENTION &gt; 0 pages someone.</li>
 *   <li>{@code tourledger.sagas.oldest.pending.age}: age of the oldest booking still on the forward path, i.e. the
 *       longest a customer has been waiting for an answer.</li>
 *   <li>{@code tourledger.sagas.overdue}: how far past its {@code next_attempt_at} the most overdue active saga is.
 *       Should stay below the poll interval plus a lease; growth means no runner is picking work up.</li>
 * </ul>
 */
@Component
class SagaGauges implements MeterBinder {

    static final List<SagaStatus> TRACKED = List.of(SagaStatus.STARTED, SagaStatus.RESERVING, SagaStatus.CHARGING,
            SagaStatus.CONFIRMING, SagaStatus.COMPENSATING, SagaStatus.CANCELLING, SagaStatus.NEEDS_ATTENTION);

    record Snapshot(Map<SagaStatus, Long> counts, double oldestPendingSeconds, double overdueSeconds) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), 0, 0);
    }

    private final JdbcClient jdbc;

    SagaGauges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        CachedSnapshot<Snapshot> snapshot = new CachedSnapshot<>(this::load, Duration.ofSeconds(10), Snapshot.EMPTY);
        for (SagaStatus status : TRACKED) {
            Gauge.builder("tourledger.sagas", snapshot, s -> s.get().counts().getOrDefault(status, 0L))
                    .description("Sagas per non-final status")
                    .tag("status", status.name())
                    .register(registry);
        }
        Gauge.builder("tourledger.sagas.oldest.pending.age", snapshot, s -> s.get().oldestPendingSeconds())
                .description("Age of the oldest booking still waiting for its final answer")
                .baseUnit("seconds")
                .register(registry);
        Gauge.builder("tourledger.sagas.overdue", snapshot, s -> s.get().overdueSeconds())
                .description("How far past its next attempt the most overdue active saga is")
                .baseUnit("seconds")
                .register(registry);
    }

    Snapshot load() {
        Map<SagaStatus, Long> counts = new EnumMap<>(SagaStatus.class);
        jdbc.sql("""
                        SELECT status, count(*) AS n FROM saga_instance
                        WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPENSATING', 'CANCELLING',
                                         'NEEDS_ATTENTION')
                        GROUP BY status
                        """)
                .query((rs, i) -> Map.entry(SagaStatus.valueOf(rs.getString("status")), rs.getLong("n")))
                .list()
                .forEach(e -> counts.put(e.getKey(), e.getValue()));
        Map<String, Object> ages = jdbc.sql("""
                        SELECT
                          coalesce(extract(epoch FROM now() - min(created_at) FILTER (
                              WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING'))), 0) AS oldest_pending,
                          coalesce(extract(epoch FROM now() - min(next_attempt_at) FILTER (
                              WHERE next_attempt_at < now())), 0) AS overdue
                        FROM saga_instance
                        WHERE status IN ('STARTED', 'RESERVING', 'CHARGING', 'CONFIRMING', 'COMPENSATING', 'CANCELLING')
                        """)
                .query().singleRow();
        return new Snapshot(counts, ((Number) ages.get("oldest_pending")).doubleValue(),
                ((Number) ages.get("overdue")).doubleValue());
    }
}
