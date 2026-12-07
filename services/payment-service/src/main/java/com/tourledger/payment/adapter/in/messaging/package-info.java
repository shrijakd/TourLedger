/**
 * Kafka listener for {@code tourledger.payment.commands} (ChargeCustomer, RefundPayment from the booking saga),
 * with blocking retries and a dead-letter topic, see {@link com.tourledger.payment.adapter.in.messaging.PaymentCommandsKafkaConfig}.
 */
package com.tourledger.payment.adapter.in.messaging;
