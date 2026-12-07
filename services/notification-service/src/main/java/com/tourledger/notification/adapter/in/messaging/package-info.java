/**
 * Kafka inbound adapter: booking events → use case, with non-blocking retry topics and a dead-letter topic.
 * Values are consumed as raw bytes and decoded by {@link com.tourledger.notification.adapter.in.messaging.BookingEventDecoder}.
 */
package com.tourledger.notification.adapter.in.messaging;
