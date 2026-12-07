package com.tourledger.messaging.outbox;

import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.TopicRecordNameStrategy;
import org.apache.avro.specific.SpecificRecord;

import java.util.Map;

/**
 * Serialises events in the Confluent wire format (magic byte + schema id + Avro body) BEFORE they reach Kafka.
 * Doing it in the service, inside the business transaction, means an event that violates its registered schema
 * fails the business transaction at the source, instead of failing later inside Kafka Connect (ADR-0003).
 *
 * <p>Subject naming is TopicRecordNameStrategy ({@code <topic>-<record full name>}), because one topic carries several
 * event types; the default TopicNameStrategy would reject the second type as "incompatible".
 */
public class AvroPayloadSerializer {

    private final KafkaAvroSerializer serializer = new KafkaAvroSerializer();

    public AvroPayloadSerializer(OutboxProperties props) {
        serializer.configure(Map.of(
                AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, props.schemaRegistryUrl(),
                AbstractKafkaSchemaSerDeConfig.AUTO_REGISTER_SCHEMAS, props.autoRegisterSchemas(),
                AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, TopicRecordNameStrategy.class.getName()),
                false);
    }

    public byte[] serialize(String topic, SpecificRecord event) {
        return serializer.serialize(topic, event);
    }
}
