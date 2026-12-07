package com.tourledger.payment.adapter.out.psp;

import com.tourledger.kernel.money.Money;
import com.tourledger.payment.application.port.out.PaymentProvider;
import com.tourledger.payment.application.port.out.PaymentProviderException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Behaves like a real PSP from the caller's point of view: idempotent by key, may fail before processing, may
 * process and then lose the response. Each write auto-commits on its own, exactly like a remote system that does
 * not care about our transactions.
 */
@Component
class SimulatedPaymentProvider implements PaymentProvider {

    private static final String DECLINE_PREFIX = "tok_decline_";

    private final JdbcClient jdbc;
    private final PspSimulation simulation;

    SimulatedPaymentProvider(JdbcClient jdbc, PspSimulation simulation) {
        this.jdbc = jdbc;
        this.simulation = simulation;
    }

    @Override
    public ChargeResult charge(ChargeInstruction instruction) {
        enterCall();
        String token = instruction.paymentMethodToken();
        boolean declined = token.startsWith(DECLINE_PREFIX);
        record(instruction.idempotencyKey(), "CHARGE", declined ? "DECLINED" : "CAPTURED",
                declined ? token.substring(DECLINE_PREFIX.length()).toUpperCase(Locale.ROOT) : null,
                instruction.amount());
        ChargeResult result = lookupCharge(instruction.idempotencyKey()).orElseThrow();
        leaveCall();
        return result;
    }

    /** A status lookup is a remote call too: it can be slow or fail during an outage. */
    @Override
    public Optional<ChargeResult> findCharge(String idempotencyKey) {
        enterCall();
        return lookupCharge(idempotencyKey);
    }

    private Optional<ChargeResult> lookupCharge(String idempotencyKey) {
        return jdbc.sql("""
                        SELECT outcome, psp_reference, decline_code FROM psp_simulator_transaction
                         WHERE idempotency_key = :key AND kind = 'CHARGE'
                        """)
                .param("key", idempotencyKey)
                .query((rs, i) -> "DECLINED".equals(rs.getString("outcome"))
                        ? (ChargeResult) new ChargeResult.Declined(rs.getString("decline_code"))
                        : new ChargeResult.Captured(rs.getString("psp_reference")))
                .optional();
    }

    @Override
    public RefundResult refund(RefundInstruction instruction) {
        enterCall();
        boolean chargeExists = jdbc.sql("""
                        SELECT count(*) FROM psp_simulator_transaction
                         WHERE psp_reference = :ref AND kind = 'CHARGE' AND outcome = 'CAPTURED'
                        """)
                .param("ref", instruction.chargePspReference()).query(Long.class).single() == 1;
        if (!chargeExists) {
            throw new PaymentProviderException("PSP: no captured charge " + instruction.chargePspReference());
        }
        record(instruction.idempotencyKey(), "REFUND", "REFUNDED", null, instruction.amount());
        RefundResult result = lookupRefund(instruction.idempotencyKey()).orElseThrow();
        leaveCall();
        return result;
    }

    @Override
    public Optional<RefundResult> findRefund(String idempotencyKey) {
        enterCall();
        return lookupRefund(idempotencyKey);
    }

    private Optional<RefundResult> lookupRefund(String idempotencyKey) {
        return jdbc.sql("SELECT psp_reference FROM psp_simulator_transaction WHERE idempotency_key = :key AND kind = 'REFUND'")
                .param("key", idempotencyKey)
                .query((rs, i) -> new RefundResult(rs.getString("psp_reference")))
                .optional();
    }

    /** A repeated key is a no-op: the PSP returns what it did the first time. */
    private void record(String key, String kind, String outcome, String declineCode, Money amount) {
        jdbc.sql("""
                        INSERT INTO psp_simulator_transaction (idempotency_key, kind, psp_reference, outcome,
                                                               decline_code, amount_minor, currency)
                        VALUES (:key, :kind, :ref, :outcome, :declineCode, :amount, :currency)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """)
                .param("key", key)
                .param("kind", kind)
                .param("ref", ("CHARGE".equals(kind) ? "psp_ch_" : "psp_rf_") + UUID.randomUUID().toString().replace("-", ""))
                .param("outcome", outcome)
                .param("declineCode", declineCode)
                .param("amount", amount.amountMinor())
                .param("currency", amount.currencyCode())
                .update();
    }

    private void enterCall() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            // A remote call inside a DB transaction holds a connection for the PSP's latency and suggests that a
            // rollback could undo the charge. It cannot. Fail fast so the mistake never reaches production.
            throw new IllegalStateException("the PSP must not be called inside a database transaction");
        }
        simulation.addLatency();
        if (simulation.outage()) {
            throw new PaymentProviderException("PSP unavailable (simulated outage, nothing processed)");
        }
    }

    private void leaveCall() {
        if (simulation.loseResponse()) {
            throw new PaymentProviderException("PSP response lost (simulated, the PSP DID process the call)");
        }
    }
}
