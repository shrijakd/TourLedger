package com.tourledger.payment.application.port.out;

import com.tourledger.kernel.money.Money;

import java.util.Optional;

/**
 * The payment service provider (PSP). Every call carries our idempotency key, and the PSP promises that a repeated
 * key returns the first result instead of moving money again. Calls happen OUTSIDE any database transaction:
 * a slow PSP must never hold a connection, and a rollback cannot undo a charge anyway.
 *
 * <p>Any failure is a {@link PaymentProviderException}: the outcome is UNKNOWN (the PSP may or may not have acted).
 * It is resolved with {@link #findCharge}/{@link #findRefund}, never by assuming either way.
 */
public interface PaymentProvider {

    ChargeResult charge(ChargeInstruction instruction);

    /** Status lookup by idempotency key: empty means the PSP never received (or never processed) the charge. */
    Optional<ChargeResult> findCharge(String idempotencyKey);

    RefundResult refund(RefundInstruction instruction);

    Optional<RefundResult> findRefund(String idempotencyKey);

    record ChargeInstruction(String idempotencyKey, Money amount, String paymentMethodToken) {
    }

    record RefundInstruction(String idempotencyKey, String chargePspReference, Money amount) {
    }

    sealed interface ChargeResult {
        record Captured(String pspReference) implements ChargeResult {
        }

        record Declined(String declineCode) implements ChargeResult {
        }
    }

    record RefundResult(String pspReference) {
    }
}
