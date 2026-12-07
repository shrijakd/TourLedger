package com.tourledger.messaging.deadletter;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Re-publishes a parked message, byte for byte with its original key and business headers, to its SOURCE topic.
 *
 * <p>Why the source topic and not a private one: it is the only way the message goes through the normal path
 * (ordering by key, retries, DLT again if still broken). Other consumer groups see it a second time too, which is
 * harmless by design: every consumer dedupes on eventId (ADR-0009). Replay is therefore at-least-once as well:
 * a crash between "sent" and "marked REPLAYED" can only cause another harmless duplicate.
 */
public class DeadLetterReplayer {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterReplayer.class);

    private final DeadLetterStore store;
    private final KafkaTemplate<String, byte[]> kafka;
    private final Clock clock;

    public DeadLetterReplayer(DeadLetterStore store, KafkaTemplate<String, byte[]> kafka, Clock clock) {
        this.store = store;
        this.kafka = kafka;
        this.clock = clock;
    }

    public DeadLetter replay(UUID id) {
        DeadLetter letter = store.find(id).orElseThrow(() -> new DeadLetterNotFoundException(id));
        if (letter.status() != DeadLetterStatus.PARKED) {
            throw new DeadLetterStateException(id, letter.status());
        }
        ProducerRecord<String, byte[]> record = new ProducerRecord<>(letter.sourceTopic(), letter.messageKey(),
                letter.payload());
        letter.headers().forEach((k, v) -> {
            if (!DeadLetterRecorder.REPLAY_OF_HEADER.equals(k)) {
                record.headers().add(k, v);
            }
        });
        record.headers().add(DeadLetterRecorder.REPLAY_OF_HEADER, id.toString().getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(record).get(10, TimeUnit.SECONDS);   // acks=all: durable before we say "replayed"
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("replay of " + id + " interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("replay of " + id + " could not be published", e);
        }
        if (!store.markReplayed(id, clock.instant())) {
            throw new DeadLetterStateException(id, store.find(id).map(DeadLetter::status).orElse(null));
        }
        log.info("dead letter {} replayed to {} (key={})", id, letter.sourceTopic(), letter.messageKey());
        return store.find(id).orElseThrow();
    }

    public DeadLetter discard(UUID id, String note) {
        DeadLetter letter = store.find(id).orElseThrow(() -> new DeadLetterNotFoundException(id));
        if (!store.markDiscarded(id, note)) {
            throw new DeadLetterStateException(id, letter.status());
        }
        return store.find(id).orElseThrow();
    }
}
