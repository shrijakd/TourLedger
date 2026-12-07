package com.tourledger.ledger.adapter.out.outbox;

import com.tourledger.events.common.EventMetadata;
import com.tourledger.events.common.Money;
import com.tourledger.events.ledger.ReconciliationCompleted;
import com.tourledger.events.ledger.ReconciliationStatus;
import com.tourledger.events.ledger.SupplierPayoutCompleted;
import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;
import com.tourledger.ledger.application.port.out.LedgerEventPublisher;
import com.tourledger.messaging.outbox.OutboxMessage;
import com.tourledger.messaging.outbox.OutboxWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/** Topic {@code tourledger.ledger.events}: payouts keyed by supplierId, reconciliations by business date. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class OutboxLedgerEventPublisher implements LedgerEventPublisher {

    private static final String PRODUCER = "ledger-service";

    private final OutboxWriter outbox;
    private final String topic;
    private final String reportingCurrency;
    private final Clock clock;

    OutboxLedgerEventPublisher(OutboxWriter outbox, @Value("${tourledger.topics.ledger-events}") String topic,
                               @Value("${tourledger.ledger.reporting-currency:EUR}") String reportingCurrency,
                               Clock clock) {
        this.outbox = outbox;
        this.topic = topic;
        this.reportingCurrency = reportingCurrency;
        this.clock = clock;
    }

    @Override
    public void payoutCompleted(PayoutView p) {
        UUID eventId = UUID.randomUUID();
        outbox.append(new OutboxMessage(eventId, "Payout", p.supplierId(), topic, SupplierPayoutCompleted.newBuilder()
                .setMetadata(metadata(eventId, "SupplierPayoutCompleted", p.payoutId().toString()))
                .setPayoutId(p.payoutId())
                .setSupplierId(p.supplierId())
                .setAmount(Money.newBuilder().setAmountMinor(p.amount().amountMinor())
                        .setCurrency(p.amount().currencyCode()).build())
                .setBookingIds(p.bookingIds().stream().map(UUID::toString).toList())
                .setValueDate(p.valueDate())
                .build()));
    }

    /**
     * The Avro event carries one trial-balance amount; it is the reporting currency's (other currencies are in the
     * stored report and, if not zero, already counted as discrepancies).
     */
    @Override
    public void reconciliationCompleted(ReconciliationReport r) {
        UUID eventId = UUID.randomUUID();
        outbox.append(new OutboxMessage(eventId, "Reconciliation", r.businessDate().toString(), topic,
                ReconciliationCompleted.newBuilder()
                        .setMetadata(metadata(eventId, "ReconciliationCompleted", r.runId().toString()))
                        .setBusinessDate(r.businessDate())
                        .setStatus(ReconciliationStatus.valueOf(r.status().name()))
                        .setDiscrepancyCount(r.discrepancies().size())
                        .setTrialBalance(Money.newBuilder()
                                .setAmountMinor(r.trialBalance().getOrDefault(reportingCurrency, 0L))
                                .setCurrency(reportingCurrency).build())
                        .build()));
    }

    private EventMetadata metadata(UUID eventId, String type, String correlationId) {
        return EventMetadata.newBuilder()
                .setEventId(eventId)
                .setEventType(type)
                .setOccurredAt(clock.instant())
                .setProducer(PRODUCER)
                .setCorrelationId(correlationId)
                .setCausationId(null)
                .build();
    }
}
