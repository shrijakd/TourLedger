/**
 * Transactional outbox (ADR-0002): Avro-serialised integration events written in the business transaction,
 * published to Kafka by Debezium (CDC on the outbox table), purged by age.
 */
package com.tourledger.booking.adapter.out.outbox;
