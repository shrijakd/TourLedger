package com.tourledger.messaging.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Clock;

/**
 * Outbox rows are only needed until Debezium has read them, but are kept for {@code retention} (7 days) for audit,
 * debugging and manual re-publish after a lost replication slot. Deleting by age outside the business transaction
 * keeps the hot path an INSERT only. Safe to run on every instance at once (idempotent DELETE).
 * Runs when the service enables scheduling ({@code @EnableScheduling}).
 */
public class OutboxRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxRetentionJob.class);

    private final JdbcClient jdbc;
    private final OutboxProperties props;
    private final Clock clock;

    public OutboxRetentionJob(JdbcClient jdbc, OutboxProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(cron = "${tourledger.outbox.retention-cron:0 30 3 * * *}")
    public void purge() {
        int deleted = jdbc.sql("DELETE FROM outbox WHERE created_at < :cutoff")
                .param("cutoff", Timestamp.from(clock.instant().minus(props.retention())))
                .update();
        if (deleted > 0) {
            log.info("outbox retention: deleted {} rows older than {}", deleted, props.retention());
        }
    }
}
