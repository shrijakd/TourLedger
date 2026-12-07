package com.tourledger.booking.application.saga;

import com.tourledger.observability.AfterCommit;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * What the saga tells operators (ADR-0019). Micrometer is a facade like SLF4J, so the application layer may use it;
 * the domain may not (ArchUnit).
 *
 * <h2>Traces</h2>
 * {@code tourledger.saga.run}: one span per run (steps until the saga waits, finishes or parks), child of whatever
 * started it: the booking request, a payment reply from Kafka, or nothing for a poller resume. Each step is a child
 * span {@code tourledger.saga.step} ("saga reserving"), and supplier HTTP calls and the outbox writes hang below it.
 * The step timer, with {@code step} and {@code result} tags, is the per-step latency on the dashboard.
 *
 * <h2>Outcomes</h2>
 * {@code tourledger.saga.outcomes{outcome, reason}} counts sagas reaching COMPLETED, COMPENSATED, CANCELLED or
 * NEEDS_ATTENTION; {@code tourledger.saga.duration{outcome}} times a booking from request to its final answer
 * (the booking SLO). Both are recorded AFTER COMMIT: a transaction that rolls back (fenced by another runner) did
 * not finish anything, and counting it would double the numbers.
 *
 * <p>Tags are bounded: statuses, outcome names and reason codes are fixed sets. Ids are span attributes only
 * (high cardinality), never metric tags.
 */
@Component
public class SagaTelemetry {

    public enum Outcome { COMPLETED, COMPENSATED, CANCELLED, NEEDS_ATTENTION }

    private final ObservationRegistry observations;
    private final MeterRegistry meters;
    private final Clock clock;

    public SagaTelemetry(ObservationRegistry observations, MeterRegistry meters, Clock clock) {
        this.observations = observations;
        this.meters = meters;
        this.clock = clock;
    }

    public void run(UUID sagaId, Runnable work) {
        Observation.createNotStarted("tourledger.saga.run", observations)
                .contextualName("saga run")
                .highCardinalityKeyValue("saga.id", sagaId.toString())
                .observe(work);
    }

    public boolean step(SagaInstance saga, BooleanSupplier work) {
        String step = saga.status().name();
        Observation observation = Observation.createNotStarted("tourledger.saga.step", observations)
                .contextualName("saga " + step.toLowerCase(Locale.ROOT))
                .lowCardinalityKeyValue("step", step)
                .highCardinalityKeyValue("saga.id", saga.sagaId().toString())
                .highCardinalityKeyValue("booking.id", saga.bookingId().value().toString())
                .highCardinalityKeyValue("saga.attempt", Integer.toString(saga.attempt()))
                .start();
        try (Observation.Scope ignored = observation.openScope()) {
            boolean progressed = work.getAsBoolean();
            observation.lowCardinalityKeyValue("result", progressed ? "advanced" : "paused");
            return progressed;
        } catch (RuntimeException e) {
            observation.lowCardinalityKeyValue("result", "error");
            observation.error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    /** Call inside the transaction that moves the saga to its outcome; recorded only if that transaction commits. */
    public void finished(SagaInstance saga, Outcome outcome) {
        String reason = outcome == Outcome.COMPLETED ? "none" : saga.compensationReasonCode();
        Duration elapsed = Duration.between(saga.startedAt(), clock.instant());
        Runnable record = () -> {
            Counter.builder("tourledger.saga.outcomes")
                    .description("Sagas that reached an outcome")
                    .tag("outcome", outcome.name())
                    .tag("reason", reason)
                    .register(meters)
                    .increment();
            if (outcome == Outcome.COMPLETED || outcome == Outcome.COMPENSATED) {
                // A cancellation's "duration" would be the booking's whole life; only request-to-answer is an SLO
                Timer.builder("tourledger.saga.duration")
                        .description("Booking request to final answer (CONFIRMED or FAILED)")
                        .tag("outcome", outcome.name())
                        .register(meters)
                        .record(elapsed);
            }
        };
        AfterCommit.run(record);
    }
}
