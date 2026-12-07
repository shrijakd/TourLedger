package com.tourledger.ledger.adapter.in.scheduler;

import com.tourledger.ledger.application.port.in.ReconcileUseCase;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;

@Component
@ConditionalOnProperty(name = "tourledger.ledger.jobs.enabled", havingValue = "true", matchIfMissing = true)
class LedgerJobs {

    private static final Logger log = LoggerFactory.getLogger(LedgerJobs.class);

    private final RunPayoutsUseCase payouts;
    private final ReconcileUseCase reconciliation;
    private final Clock clock;

    LedgerJobs(RunPayoutsUseCase payouts, ReconcileUseCase reconciliation, Clock clock) {
        this.payouts = payouts;
        this.reconciliation = reconciliation;
        this.clock = clock;
    }

    @Scheduled(cron = "${tourledger.ledger.jobs.payout-cron:0 0 6 * * MON-FRI}", zone = "UTC")
    void payoutRun() {
        var done = payouts.runPayouts(LocalDate.now(clock.withZone(ZoneOffset.UTC)));
        log.info("payout run: {} payout(s)", done.size());
    }

    /** Yesterday (UTC) is complete by now: every capture of that date has been booked or is late enough to flag. */
    @Scheduled(cron = "${tourledger.ledger.jobs.reconciliation-cron:0 15 2 * * *}", zone = "UTC")
    void dailyReconciliation() {
        var report = reconciliation.reconcile(LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1));
        log.info("reconciliation {}: {} ({} discrepancies)", report.businessDate(), report.status(),
                report.discrepancies().size());
    }
}
