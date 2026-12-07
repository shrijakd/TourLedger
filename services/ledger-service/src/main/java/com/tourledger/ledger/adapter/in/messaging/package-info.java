/**
 * Kafka listeners for booking and payment events. Non-blocking retry topics (like notification-service): every
 * journal entry balances on its own, so the order between them does not matter and a failing event must not hold
 * the others back. Idempotent by journal-entry source key.
 */
package com.tourledger.ledger.adapter.in.messaging;
