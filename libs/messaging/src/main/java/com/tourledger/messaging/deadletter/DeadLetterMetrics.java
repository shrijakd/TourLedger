package com.tourledger.messaging.deadletter;

import com.tourledger.observability.CachedSnapshot;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

import java.time.Duration;

/**
 * {@code tourledger.dead_letters.parked}: messages in this service's dead_letter table waiting for an operator.
 * Anything above zero is an alert (ADR-0019): a parked message is a booking, payment or ledger entry that has not
 * happened yet. Counted from the table, not from DLT publishes, so it goes back down when someone replays or
 * discards, and survives restarts.
 */
public class DeadLetterMetrics implements MeterBinder {

    private final DeadLetterStore store;

    public DeadLetterMetrics(DeadLetterStore store) {
        this.store = store;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        CachedSnapshot<Long> parked = new CachedSnapshot<>(store::countParked, Duration.ofSeconds(10), 0L);
        Gauge.builder("tourledger.dead_letters.parked", parked, s -> s.get().doubleValue())
                .description("Dead letters waiting for replay or discard")
                .register(registry);
    }
}
