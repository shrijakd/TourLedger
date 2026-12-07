package com.tourledger.messaging.idempotency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Duration;

/**
 * Deletes {@code processed_event} markers older than {@code retention} (ADR-0013's open point). A marker only has to
 * outlive every way the same event can come back: Kafka retention of the source topic, the retry topics, and a DLT
 * replay. 30 days is far beyond all of them. Enabled per service by setting
 * {@code tourledger.messaging.processed-events.retention} (only services with the table set it). Idempotent DELETE,
 * safe on every instance.
 */
public class ProcessedEventsRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(ProcessedEventsRetentionJob.class);

    private final ProcessedEvents processedEvents;
    private final Duration retention;
    private final Clock clock;

    public ProcessedEventsRetentionJob(ProcessedEvents processedEvents, Duration retention, Clock clock) {
        this.processedEvents = processedEvents;
        this.retention = retention;
        this.clock = clock;
    }

    @Scheduled(cron = "${tourledger.messaging.processed-events.retention-cron:0 45 3 * * *}")
    public void purge() {
        int deleted = processedEvents.purgeOlderThan(clock.instant().minus(retention));
        if (deleted > 0) {
            log.info("processed_event retention: deleted {} markers older than {}", deleted, retention);
        }
    }
}
