package com.tourledger.ledger.application.service;

import com.tourledger.ledger.application.port.in.RecordLedgerEventUseCase;
import com.tourledger.ledger.application.port.out.JournalRepository;
import com.tourledger.ledger.application.port.out.PayablesRepository;
import com.tourledger.ledger.domain.model.JournalEntry;
import com.tourledger.ledger.domain.model.LedgerRules;
import com.tourledger.ledger.domain.model.LedgerRules.CancelledCost;
import com.tourledger.ledger.domain.model.LedgerRules.SupplierCost;
import com.tourledger.observability.AfterCommit;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * One transaction per fact: journal entry + (for confirmations) supplier obligations. The entry's source key is the
 * idempotency check: a redelivered or replayed event finds its entry and changes nothing. No processed_event table
 * is needed, the business key is stronger (it also catches the same fact re-published under a new eventId).
 */
@Service
@Transactional
class LedgerRecorder implements RecordLedgerEventUseCase {

    private final JournalRepository journal;
    private final PayablesRepository payables;
    private final MeterRegistry meters;

    LedgerRecorder(JournalRepository journal, PayablesRepository payables, MeterRegistry meters) {
        this.journal = journal;
        this.payables = payables;
        this.meters = meters;
    }

    /**
     * {@code tourledger.ledger.events{event, result}}: facts booked (RECORDED) or recognised as already booked
     * (DUPLICATE), counted after commit (ADR-0019). Duplicates are normal (at-least-once delivery); a burst of them
     * means a replay or a producer re-publishing.
     */
    @Override
    public Outcome record(LedgerEvent event) {
        Outcome outcome = book(event);
        String eventName = event.getClass().getSimpleName();
        AfterCommit.run(() -> Counter.builder("tourledger.ledger.events")
                .description("Ledger facts booked or recognised as duplicates")
                .tag("event", eventName)
                .tag("result", outcome.name())
                .register(meters)
                .increment());
        return outcome;
    }

    private Outcome book(LedgerEvent event) {
        LocalDate businessDate = LocalDate.ofInstant(event.occurredAt(), ZoneOffset.UTC);
        return switch (event) {
            case PaymentCaptured e -> append(LedgerRules.paymentCaptured(e.eventId(), e.paymentId(), e.bookingId(),
                    e.amount(), e.pspReference(), businessDate));
            case PaymentRefunded e -> append(LedgerRules.paymentRefunded(e.eventId(), e.refundId(), e.bookingId(),
                    e.amount(), e.pspReference(), businessDate));
            case BookingConfirmed e -> confirmed(e, businessDate);
            case BookingCancelled e -> cancelled(e, businessDate);
        };
    }

    /**
     * Balances on its own, like every rule, so it may even be booked before the BookingConfirmed it reverses (that one
     * could be sitting in a retry topic): the negative obligation then simply waits for the positive one, and payouts
     * pay the net amount.
     */
    private Outcome cancelled(BookingCancelled e, LocalDate businessDate) {
        List<CancelledCost> lines = e.lines().stream()
                .map(l -> new CancelledCost(l.supplierId(), l.cost(), l.penalty())).toList();
        Optional<JournalEntry> entry = LedgerRules.bookingCancelled(e.eventId(), e.bookingId(), e.customerRefund(),
                lines, businessDate);
        if (entry.isEmpty()) {
            return Outcome.RECORDED;   // nothing moves: the penalties are the full cost and nothing is refunded
        }
        if (!journal.append(entry.get())) {
            return Outcome.DUPLICATE;
        }
        LedgerRules.released(lines).forEach((supplier, released) -> {
            payables.upsertSupplier(supplier.supplierId(), null);
            payables.addCancellationAdjustment(e.bookingId(), supplier.supplierId(), released, entry.get().id());
        });
        return Outcome.RECORDED;
    }

    private Outcome confirmed(BookingConfirmed e, LocalDate businessDate) {
        List<SupplierCost> costs = e.lines().stream().map(l -> new SupplierCost(l.supplierId(), l.cost())).toList();
        JournalEntry entry = LedgerRules.bookingConfirmed(e.eventId(), e.bookingId(), e.totalSellPrice(), costs,
                businessDate);
        if (!journal.append(entry)) {
            return Outcome.DUPLICATE;
        }
        e.lines().forEach(l -> payables.upsertSupplier(l.supplierId(), l.supplierCountry()));
        LedgerRules.payables(costs).forEach((supplier, amount) ->
                payables.addObligation(e.bookingId(), supplier.supplierId(), amount, entry.id()));
        return Outcome.RECORDED;
    }

    private Outcome append(JournalEntry entry) {
        return journal.append(entry) ? Outcome.RECORDED : Outcome.DUPLICATE;
    }
}
