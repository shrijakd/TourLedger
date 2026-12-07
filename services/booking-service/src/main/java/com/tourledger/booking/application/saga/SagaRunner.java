package com.tourledger.booking.application.saga;

import com.tourledger.booking.application.port.out.SagaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * Two ways a saga gets executed:
 * <ol>
 *   <li><b>Kick-off:</b> right after the booking transaction commits (fast path, no polling delay).</li>
 *   <li><b>Recovery poller:</b> every second, claims sagas whose lease expired or whose retry is due:
 *       crashed instances, retries after unknown outcomes, sagas that never got their kick-off.</li>
 * </ol>
 * Correctness never depends on (1); it only lowers latency. (2) alone would complete every saga.
 */
@Component
public class SagaRunner {

    private static final Logger log = LoggerFactory.getLogger(SagaRunner.class);

    private final BookingSagaOrchestrator orchestrator;
    private final SagaRepository sagas;
    private final ExecutorService executor;
    private final SagaSettings settings;
    private final Clock clock;
    /**
     * Local de-duplication: sagas this instance is running, mapped to "run again when done". A kick that arrives
     * while the saga runs (e.g. a payment reply) is NOT dropped: the reply leased the saga to this instance, and if
     * the current run is fenced off by that very reply, nobody else would touch the saga until the lease expires.
     */
    private final ConcurrentHashMap<UUID, Boolean> running = new ConcurrentHashMap<>();

    private final boolean recoveryEnabled;

    private final SagaTelemetry telemetry;

    public SagaRunner(BookingSagaOrchestrator orchestrator, SagaRepository sagas,
                      @Qualifier("sagaExecutor") ExecutorService executor, SagaSettings settings, Clock clock,
                      @Value("${tourledger.saga.recovery.enabled:true}") boolean recoveryEnabled,
                      SagaTelemetry telemetry) {
        this.telemetry = telemetry;
        this.orchestrator = orchestrator;
        this.sagas = sagas;
        this.executor = executor;
        this.settings = settings;
        this.clock = clock;
        this.recoveryEnabled = recoveryEnabled;
    }

    /** AFTER_COMMIT: never start a saga for a booking whose transaction might still roll back. */
    @TransactionalEventListener
    public void onSagaStarted(SagaStartRequested event) {
        submit(event.sagaId());
    }

    @Scheduled(fixedDelayString = "${tourledger.saga.poll-interval:PT1S}")
    public void resumeDueSagas() {
        if (!recoveryEnabled) {
            return;
        }
        Instant now = clock.instant();
        List<UUID> claimed = sagas.claimDue(now, now.plus(settings.lease()), settings.pollBatch());
        claimed.forEach(this::submit);
    }

    private void submit(UUID sagaId) {
        boolean[] start = {false};
        running.compute(sagaId, (id, rerun) -> {
            if (rerun == null) {
                start[0] = true;
                return Boolean.FALSE;
            }
            return Boolean.TRUE;   // already running here: run once more when the current run ends
        });
        if (!start[0]) {
            return;
        }
        try {
            executor.execute(() -> {
                do {
                    runOnce(sagaId);
                } while (rerunRequested(sagaId));
            });
        } catch (RejectedExecutionException shuttingDown) {
            running.remove(sagaId); // the lease expires and another instance resumes it
        }
    }

    private void runOnce(UUID sagaId) {
        try {
            telemetry.run(sagaId, () -> orchestrator.run(sagaId));
        } catch (OptimisticLockingFailureException e) {
            log.info("saga {} was advanced by another runner, stepping back", sagaId);
        } catch (RuntimeException e) {
            log.warn("saga {} run failed, it will be resumed when its lease expires", sagaId, e);
        }
    }

    /** Atomically: either consume a pending rerun request, or mark the saga as no longer running here. */
    private boolean rerunRequested(UUID sagaId) {
        boolean[] again = {false};
        running.compute(sagaId, (id, rerun) -> {
            if (Boolean.TRUE.equals(rerun)) {
                again[0] = true;
                return Boolean.FALSE;
            }
            return null;
        });
        return again[0];
    }
}
