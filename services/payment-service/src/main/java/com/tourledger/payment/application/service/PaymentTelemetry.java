package com.tourledger.payment.application.service;

import com.tourledger.payment.application.port.out.PaymentProvider.ChargeResult;
import com.tourledger.payment.application.port.out.PaymentProviderException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.stereotype.Component;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * {@code tourledger.psp.calls}: one observation per PSP call (ADR-0019), a span "psp charge" in the trace of the
 * command, and a timer tagged with
 * <ul>
 *   <li>{@code operation}: charge, find_charge, refund, find_refund;</li>
 *   <li>{@code outcome}: captured, declined, refunded, not_found, or <b>unknown</b> (timeout, 5xx, lost answer).</li>
 * </ul>
 * The rate of {@code outcome="unknown"} is the PSP's health as we experience it, and the reason payments stay
 * PENDING; the lookups that resolve them show up as {@code find_*}. Decline codes are not tags: they come from the
 * PSP and are not a bounded set. Idempotency keys are span attributes only.
 */
@Component
class PaymentTelemetry {

    private final ObservationRegistry observations;

    PaymentTelemetry(ObservationRegistry observations) {
        this.observations = observations;
    }

    <T> T pspCall(String operation, String idempotencyKey, Supplier<T> call, Function<T, String> outcome) {
        Observation observation = Observation.createNotStarted("tourledger.psp.calls", observations)
                .contextualName("psp " + operation)
                .lowCardinalityKeyValue("operation", operation)
                .highCardinalityKeyValue("idempotency.key", idempotencyKey)
                .start();
        try (Observation.Scope ignored = observation.openScope()) {
            T result = call.get();
            observation.lowCardinalityKeyValue("outcome", outcome.apply(result));
            return result;
        } catch (PaymentProviderException e) {
            observation.lowCardinalityKeyValue("outcome", "unknown");
            observation.error(e);
            throw e;
        } catch (RuntimeException e) {
            observation.lowCardinalityKeyValue("outcome", "error");
            observation.error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    static String outcomeOf(ChargeResult result) {
        return switch (result) {
            case ChargeResult.Captured c -> "captured";
            case ChargeResult.Declined d -> "declined";
        };
    }
}
