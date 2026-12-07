package com.tourledger.supplier.application.service;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Re-runs a whole transaction when it lost an optimistic-lock race or a unique-key race.
 * The operation passed in MUST open its own transaction, so every attempt re-reads fresh data.
 *
 * <p>Jittered backoff spreads out the retries of many threads that collided on the same hot row
 * (the "last room in Paris" flash-sale case), instead of having them collide again in lockstep.
 */
final class ConcurrencyRetry {

    static final int MAX_ATTEMPTS = 10;

    private ConcurrencyRetry() {
    }

    static <T> T run(Supplier<T> transactionalOperation) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionalOperation.get();
            } catch (DuplicateKeyException | TransientDataAccessException e) {
                // TransientDataAccessException covers OptimisticLockingFailureException, deadlocks and lock timeouts
                if (attempt >= MAX_ATTEMPTS) {
                    throw new ConcurrencyConflictException(e);
                }
                sleepQuietly(ThreadLocalRandom.current().nextLong(1, 5L * attempt + 2));
            }
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyConflictException(e);
        }
    }
}
