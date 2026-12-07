package com.tourledger.payment.adapter.out.metrics;

import com.tourledger.observability.CachedSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Money whose fate we do not know yet (ADR-0014, ADR-0019), from the payment and refund tables:
 * <ul>
 *   <li>{@code tourledger.payments.pending{kind=charge|refund}}: accepted, no final PSP answer yet;</li>
 *   <li>{@code tourledger.payments.pending.oldest.age{kind}}: the oldest of them. Normally seconds; minutes mean the
 *       PSP keeps answering "unknown" and a customer's booking is waiting on it. That is the alert, not the count:
 *       a burst of bookings legitimately makes many payments pending for a moment.</li>
 * </ul>
 */
@Component
class PaymentGauges implements MeterBinder {

    record Pending(long count, double oldestSeconds) {
    }

    private final JdbcClient jdbc;

    PaymentGauges(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        CachedSnapshot<Map<String, Pending>> snapshot = new CachedSnapshot<>(this::load, Duration.ofSeconds(10), Map.of());
        for (String kind : new String[] {"charge", "refund"}) {
            Gauge.builder("tourledger.payments.pending", snapshot, s -> s.get().getOrDefault(kind, new Pending(0, 0)).count())
                    .description("Charges or refunds without a final PSP answer")
                    .tag("kind", kind)
                    .register(registry);
            Gauge.builder("tourledger.payments.pending.oldest.age", snapshot,
                            s -> s.get().getOrDefault(kind, new Pending(0, 0)).oldestSeconds())
                    .description("Age of the oldest charge or refund without a final PSP answer")
                    .tag("kind", kind)
                    .baseUnit("seconds")
                    .register(registry);
        }
    }

    Map<String, Pending> load() {
        Map<String, Pending> pending = new HashMap<>();
        jdbc.sql("""
                        SELECT 'charge' AS kind, count(*) AS n,
                               coalesce(extract(epoch FROM now() - min(created_at)), 0) AS oldest
                          FROM payment WHERE status = 'PENDING'
                        UNION ALL
                        SELECT 'refund', count(*), coalesce(extract(epoch FROM now() - min(created_at)), 0)
                          FROM refund WHERE status = 'PENDING'
                        """)
                .query((rs, i) -> pending.put(rs.getString("kind"),
                        new Pending(rs.getLong("n"), rs.getDouble("oldest"))))
                .list();
        return pending;
    }
}
