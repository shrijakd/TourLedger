package com.tourledger.ledger.adapter.out.metrics;

import com.tourledger.observability.CachedSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

/**
 * The money checks operators watch (ADR-0015, ADR-0019), from the latest reconciliation run:
 * <ul>
 *   <li>{@code tourledger.ledger.reconciliation.discrepancies}: what the last run found. &gt; 0 pages finance and
 *       engineering: the ledger and the PSP disagree about real money.</li>
 *   <li>{@code tourledger.ledger.reconciliation.age}: seconds since the last run completed. A daily job that
 *       silently stops running is as bad as one that finds problems; &gt; 26 h alerts.</li>
 *   <li>{@code tourledger.ledger.reconciliation.runs}: 1 once any run exists, so "never ran" is distinguishable from
 *       "ran long ago" (a fresh environment) without an alert on day one.</li>
 * </ul>
 */
@Component
class LedgerGauges implements MeterBinder {

    record Latest(long discrepancies, double ageSeconds, long runs) {
        static final Latest NONE = new Latest(0, 0, 0);
    }

    private final JdbcClient jdbc;

    LedgerGauges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        CachedSnapshot<Latest> latest = new CachedSnapshot<>(this::load, Duration.ofSeconds(30), Latest.NONE);
        Gauge.builder("tourledger.ledger.reconciliation.discrepancies", latest, s -> s.get().discrepancies())
                .description("Discrepancies found by the latest reconciliation run")
                .register(registry);
        Gauge.builder("tourledger.ledger.reconciliation.age", latest, s -> s.get().ageSeconds())
                .description("Time since the latest reconciliation run completed")
                .baseUnit("seconds")
                .register(registry);
        Gauge.builder("tourledger.ledger.reconciliation.runs", latest, s -> Math.min(s.get().runs(), 1))
                .description("1 if any reconciliation run exists")
                .register(registry);
    }

    Latest load() {
        Map<String, Object> row = jdbc.sql("""
                        SELECT
                          (SELECT discrepancy_count FROM reconciliation_run ORDER BY completed_at DESC LIMIT 1) AS discrepancies,
                          extract(epoch FROM now() - (SELECT max(completed_at) FROM reconciliation_run)) AS age,
                          (SELECT count(*) FROM reconciliation_run) AS runs
                        """)
                .query().singleRow();
        return new Latest(row.get("discrepancies") == null ? 0 : ((Number) row.get("discrepancies")).longValue(),
                row.get("age") == null ? 0 : ((Number) row.get("age")).doubleValue(),
                ((Number) row.get("runs")).longValue());
    }
}
