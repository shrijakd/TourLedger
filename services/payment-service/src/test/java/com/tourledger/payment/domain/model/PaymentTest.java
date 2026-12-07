package com.tourledger.payment.domain.model;

import com.tourledger.kernel.money.Money;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final UUID BOOKING = UUID.randomUUID();
    private static final Money EUR_100 = Money.ofMinor(10_000, "EUR");

    static Payment pending() {
        return Payment.request(UUID.randomUUID(), "saga-1:charge", BOOKING, "agency-42", EUR_100, "tok_visa",
                "saga-1", UUID.randomUUID().toString(), NOW);
    }

    @Test
    void newChargeIsPendingAndDueNow() {
        Payment p = pending();
        assertThat(p.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(p.nextAttemptAt()).isEqualTo(NOW);
        assertThat(p.outcomeUnknown()).isFalse();
    }

    @Test
    void rejectsNonPositiveAmountsAndMissingTokens() {
        assertThatThrownBy(() -> Payment.request(UUID.randomUUID(), "k", BOOKING, "c", Money.zero("EUR"), "tok",
                "s", "e", NOW)).isInstanceOf(PaymentRuleViolation.class);
        assertThatThrownBy(() -> Payment.request(UUID.randomUUID(), "k", BOOKING, "c", EUR_100, " ", "s", "e", NOW))
                .isInstanceOf(PaymentRuleViolation.class);
    }

    @Test
    void fingerprintSeparatesDuplicatesFromKeyReuse() {
        Payment p = pending();
        assertThat(p.sameRequestAs(Payment.fingerprint(BOOKING, "agency-42", EUR_100, "tok_visa"))).isTrue();
        assertThat(p.sameRequestAs(Payment.fingerprint(BOOKING, "agency-42", Money.ofMinor(10_001, "EUR"),
                "tok_visa"))).isFalse();
        assertThat(p.sameRequestAs(Payment.fingerprint(BOOKING, "agency-42", EUR_100, "tok_other"))).isFalse();
    }

    @Nested
    class Outcomes {

        @Test
        void unknownOutcomeStaysPendingWithARetryTime() {
            Payment p = pending();
            p.outcomeUnknown("timeout", NOW.plusSeconds(2));
            assertThat(p.status()).isEqualTo(PaymentStatus.PENDING);
            assertThat(p.outcomeUnknown()).isTrue();
            assertThat(p.nextAttemptAt()).isEqualTo(NOW.plusSeconds(2));
        }

        @Test
        void captureNeedsAPspReferenceAndClearsTheError() {
            Payment p = pending();
            p.outcomeUnknown("timeout", NOW.plusSeconds(2));
            assertThatThrownBy(() -> p.captured(" ", NOW)).isInstanceOf(PaymentRuleViolation.class);

            p.captured("psp_1", NOW);
            assertThat(p.status()).isEqualTo(PaymentStatus.CAPTURED);
            assertThat(p.pspReference()).contains("psp_1");
            assertThat(p.capturedAt()).contains(NOW);
            assertThat(p.lastError()).isEmpty();
        }

        @Test
        void aDecidedPaymentNeverChangesItsMind() {
            Payment captured = pending();
            captured.captured("psp_1", NOW);
            assertThatThrownBy(() -> captured.declined("LATE", NOW)).isInstanceOf(PaymentRuleViolation.class);
            assertThatThrownBy(() -> captured.outcomeUnknown("x", NOW)).isInstanceOf(PaymentRuleViolation.class);

            Payment declined = pending();
            declined.declined("INSUFFICIENT_FUNDS", NOW);
            assertThat(declined.declineCode()).contains("INSUFFICIENT_FUNDS");
            assertThatThrownBy(() -> declined.captured("psp_2", NOW)).isInstanceOf(PaymentRuleViolation.class);
        }
    }

    @Nested
    class Refunds {

        @Test
        void onlyCapturedMoneyCanBeRefunded() {
            Payment p = pending();
            assertThatThrownBy(() -> Refund.request(UUID.randomUUID(), "saga-1:refund", p, EUR_100, "r", "s", "e", NOW))
                    .isInstanceOf(PaymentRuleViolation.class);
        }

        @Test
        void refundIsLimitedToTheCapturedAmountAndCurrency() {
            Payment p = pending();
            p.captured("psp_1", NOW);
            assertThatThrownBy(() -> p.checkRefundable(Money.ofMinor(10_001, "EUR")))
                    .isInstanceOf(PaymentRuleViolation.class);
            assertThatThrownBy(() -> p.checkRefundable(Money.ofMinor(100, "USD")))
                    .isInstanceOf(PaymentRuleViolation.class);
        }

        @Test
        void fullRefundMarksThePaymentRefunded() {
            Payment p = pending();
            p.captured("psp_1", NOW);
            Refund r = Refund.request(UUID.randomUUID(), "saga-1:refund", p, EUR_100, "PAYMENT_DECLINED", "saga-1",
                    "e", NOW);
            r.succeeded("psp_rf_1", NOW.plusSeconds(5));
            assertThat(r.status()).isEqualTo(RefundStatus.SUCCEEDED);
            assertThat(r.refundsAllOf(p)).isTrue();

            p.refunded(NOW.plusSeconds(5));
            assertThat(p.status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(p.capturedAt()).contains(NOW);   // the capture still happened that day (settlement report)
            assertThatThrownBy(() -> r.succeeded("psp_rf_2", NOW)).isInstanceOf(PaymentRuleViolation.class);
        }
    }
}
