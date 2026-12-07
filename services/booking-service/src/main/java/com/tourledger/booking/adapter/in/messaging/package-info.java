/**
 * Kafka listener for saga replies (PaymentCaptured, PaymentFailed, PaymentRefunded): idempotent via processed_event,
 * blocking retries to keep per-booking order, then dead-letter topic → dead_letter table.
 */
package com.tourledger.booking.adapter.in.messaging;
