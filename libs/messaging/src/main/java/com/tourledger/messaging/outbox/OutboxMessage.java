package com.tourledger.messaging.outbox;

import org.apache.avro.specific.SpecificRecord;

import java.util.Objects;
import java.util.UUID;

/**
 * One event or command to publish.
 *
 * @param eventId       = {@code metadata.eventId} of the payload; the outbox primary key and the consumers'
 *                      idempotency key (Debezium copies it into the {@code id} header)
 * @param aggregateType e.g. Booking, Payment, Payout
 * @param aggregateId   Kafka message key: all messages of one aggregate land in one partition, in commit order
 * @param topic         destination topic (Debezium's EventRouter routes by this column)
 * @param payload       Avro record; its simple name becomes the {@code eventType} header
 */
public record OutboxMessage(UUID eventId, String aggregateType, String aggregateId, String topic,
                            SpecificRecord payload) {

    public OutboxMessage {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(aggregateType, "aggregateType");
        Objects.requireNonNull(aggregateId, "aggregateId");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(payload, "payload");
    }

    public String eventType() {
        return payload.getSchema().getName();
    }
}
