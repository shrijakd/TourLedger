/**
 * Payment and Refund aggregates. Pure Java: no Spring, Kafka, Avro or JDBC (enforced by HexagonalArchitectureTest).
 *
 * <p>The central rule: a PENDING payment is never decided by guessing. Only the payment provider's answer (to the
 * call, or to a later status lookup by idempotency key) may move it to CAPTURED or DECLINED. See ADR-0014.
 */
package com.tourledger.payment.domain.model;
