package com.tourledger.ledger.application.service;

import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase;
import com.tourledger.ledger.application.port.out.JournalRepository;
import com.tourledger.ledger.application.port.out.LedgerEventPublisher;
import com.tourledger.ledger.application.port.out.PayablesRepository;
import com.tourledger.ledger.application.port.out.PayablesRepository.UnpaidObligation;
import com.tourledger.ledger.application.port.out.WorkingCalendars;
import com.tourledger.ledger.domain.model.JournalEntry;
import com.tourledger.ledger.domain.model.LedgerRules;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One payout per supplier and currency for everything still owed. The value date is the first working day on or
 * after the run date IN THE SUPPLIER'S COUNTRY: a payout "on" French Christmas or a Belgian national day would
 * otherwise sit at the bank, and the supplier would (rightly) say we paid late.
 *
 * <p>The whole run is one transaction under an advisory lock: payout rows, journal entries, obligations marked paid
 * and SupplierPayoutCompleted events commit together or not at all.
 */
@Service
class PayoutService implements RunPayoutsUseCase {

    private final PayablesRepository payables;
    private final JournalRepository journal;
    private final WorkingCalendars calendars;
    private final LedgerEventPublisher events;

    PayoutService(PayablesRepository payables, JournalRepository journal, WorkingCalendars calendars,
                  LedgerEventPublisher events) {
        this.payables = payables;
        this.journal = journal;
        this.calendars = calendars;
        this.events = events;
    }

    @Override
    @Transactional
    public List<PayoutView> runPayouts(LocalDate runDate) {
        payables.lockPayoutRun();
        Map<String, List<UnpaidObligation>> bySupplierAndCurrency = new LinkedHashMap<>();
        for (UnpaidObligation o : payables.unpaidObligations()) {
            bySupplierAndCurrency.computeIfAbsent(o.supplierId() + "|" + o.amount().currencyCode(),
                    k -> new ArrayList<>()).add(o);
        }
        List<PayoutView> done = new ArrayList<>();
        for (List<UnpaidObligation> group : bySupplierAndCurrency.values()) {
            Money net = group.stream().map(UnpaidObligation::amount).reduce(Money::plus).orElseThrow();
            if (net.isPositive()) {
                done.add(pay(group, net, runDate));
            }
            // net <= 0: cancellations outweigh what we owe (the supplier owes us). Nothing is paid; the obligations
            // stay open and are set off against the supplier's next bookings.
        }
        return done;
    }

    private PayoutView pay(List<UnpaidObligation> group, Money total, LocalDate runDate) {
        UnpaidObligation first = group.getFirst();
        List<UUID> bookingIds = group.stream().map(UnpaidObligation::bookingId).distinct().toList();
        LocalDate valueDate = calendars.forCountry(first.supplierCountry()).nextWorkingDayOnOrAfter(runDate);

        UUID payoutId = UUID.randomUUID();
        JournalEntry entry = LedgerRules.supplierPayout(payoutId, first.supplierId(), total, valueDate);
        journal.append(entry);
        PayoutView payout = new PayoutView(payoutId, first.supplierId(), first.supplierCountry(), total, runDate,
                valueDate, bookingIds);
        payables.insertPayout(payout, entry.id());
        int marked = payables.markPaid(first.supplierId(), total.currencyCode(), bookingIds, payoutId);
        if (marked != group.size()) {
            // e.g. a cancellation adjustment arrived between listing and marking: retry on the next run
            throw new IllegalStateException("payout " + payoutId + " would settle " + group.size()
                    + " obligations but only " + marked + " were still unpaid; run rolled back");
        }
        events.payoutCompleted(payout);
        return payout;
    }
}
