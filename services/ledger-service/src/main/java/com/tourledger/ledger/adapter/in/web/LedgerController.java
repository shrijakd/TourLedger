package com.tourledger.ledger.adapter.in.web;

import com.tourledger.ledger.application.port.in.LedgerQueries;
import com.tourledger.ledger.application.port.in.LedgerQueries.AccountBalance;
import com.tourledger.ledger.application.port.in.LedgerQueries.SupplierPayable;
import com.tourledger.ledger.application.port.in.ReconcileUseCase;
import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;
import com.tourledger.ledger.domain.model.JournalEntry;
import com.tourledger.ledger.domain.model.Posting;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Ledger", description = "Double-entry journal, supplier payouts, reconciliation")
class LedgerController {

    private final LedgerQueries queries;
    private final RunPayoutsUseCase payouts;
    private final ReconcileUseCase reconciliation;
    private final Clock clock;

    LedgerController(LedgerQueries queries, RunPayoutsUseCase payouts, ReconcileUseCase reconciliation, Clock clock) {
        this.queries = queries;
        this.payouts = payouts;
        this.reconciliation = reconciliation;
        this.clock = clock;
    }

    @GetMapping("/accounts")
    @Operation(summary = "Balance per account and currency. Signed: debit positive, credit negative.")
    List<AccountBalance> accounts() {
        return queries.balances();
    }

    @GetMapping("/journal-entries")
    List<EntryResponse> entries(@RequestParam UUID bookingId) {
        return queries.entriesOfBooking(bookingId).stream().map(EntryResponse::of).toList();
    }

    @GetMapping("/trial-balance")
    @Operation(summary = "Sum of postings per currency for a business date (or all time). Always zero.")
    Map<String, Long> trialBalance(@RequestParam(required = false)
                                   @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return queries.trialBalance(date);
    }

    @GetMapping("/payables")
    List<SupplierPayable> payables() {
        return queries.payables();
    }

    @GetMapping("/payouts")
    List<PayoutView> payouts(@RequestParam(required = false) String supplierId) {
        return queries.payouts(supplierId);
    }

    @PostMapping("/payouts/run")
    @Operation(summary = "Pay every supplier what is owed. Value dates fall on the supplier country's working days.")
    List<PayoutView> runPayouts(@RequestParam(required = false)
                                @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return payouts.runPayouts(date != null ? date : LocalDate.now(clock.withZone(ZoneOffset.UTC)));
    }

    @PostMapping("/reconciliations")
    @Operation(summary = "Reconcile one UTC business date against payment-service's settlement report.")
    ReconciliationReport reconcile(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reconciliation.reconcile(date);
    }

    @GetMapping("/reconciliations/{date}")
    ResponseEntity<ReconciliationReport> latest(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ResponseEntity.of(queries.latestReconciliation(date));
    }

    record EntryResponse(UUID id, String sourceKey, String type, UUID sourceEventId, String externalReference,
                         LocalDate businessDate, String description, List<PostingResponse> postings) {
        static EntryResponse of(JournalEntry e) {
            return new EntryResponse(e.id(), e.sourceKey(), e.type().name(), e.sourceEventId(), e.externalReference(),
                    e.businessDate(), e.description(), e.postings().stream().map(PostingResponse::of).toList());
        }
    }

    record PostingResponse(String account, String side, long amountMinor, String currency, String supplierId) {
        static PostingResponse of(Posting p) {
            return new PostingResponse(p.account().code() + " " + p.account().name(), p.isDebit() ? "DEBIT" : "CREDIT",
                    p.amount().amountMinor(), p.amount().currencyCode(), p.supplierId());
        }
    }
}
