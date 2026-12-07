/**
 * Use cases: accept a payment command (Kafka listener), process the PSP work (after-commit kick and recovery
 * poller), and read payments, unresolved work and the daily settlement report (REST).
 */
package com.tourledger.payment.application.port.in;
