package com.tourledger.payment.application.port.in;

import com.tourledger.kernel.money.Money;

import java.util.UUID;

/**
 * Accepts a command from the booking saga. Only RECORDS the work (fast, one DB transaction); the PSP is called
 * after commit, outside any transaction, by {@link ProcessPaymentsUseCase}.
 */
public interface HandlePaymentCommandUseCase {

    Outcome handle(PaymentCommand command);

    enum Outcome {
        /** New work recorded. */
        ACCEPTED,
        /** Same idempotency key, same content: already recorded, nothing to do (the reply is already on its way). */
        DUPLICATE
    }

    sealed interface PaymentCommand {
        UUID commandId();

        String idempotencyKey();

        UUID bookingId();

        String correlationId();
    }

    record Charge(UUID commandId, String idempotencyKey, UUID bookingId, String customerId, Money amount,
                  String paymentMethodToken, String correlationId) implements PaymentCommand {
    }

    record Refund(UUID commandId, String idempotencyKey, UUID bookingId, UUID paymentId, Money amount, String reason,
                  String correlationId) implements PaymentCommand {
    }
}
