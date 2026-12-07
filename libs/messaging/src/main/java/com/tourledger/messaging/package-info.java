/**
 * Kafka plumbing shared by every service.
 * <ul>
 *   <li>Producers: {@link com.tourledger.messaging.outbox.OutboxWriter} (transactional outbox, ADR-0002).</li>
 *   <li>Consumers: {@link com.tourledger.messaging.idempotency.ProcessedEvents} (idempotent consumer),
 *       {@link com.tourledger.messaging.deadletter.DeadLetterRecorder} (DLT → table) and
 *       {@link com.tourledger.messaging.deadletter.DeadLetterReplayer} (table → source topic) with an admin API
 *       (ADR-0009, ADR-0013).</li>
 * </ul>
 */
package com.tourledger.messaging;
