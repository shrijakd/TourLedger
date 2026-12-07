/**
 * Use-case implementations. The flow for every money movement (ADR-0014):
 * <ol>
 *   <li>{@link com.tourledger.payment.application.service.PaymentCommandService}: record the work (PENDING) in one
 *       short transaction; a redelivered command finds it by idempotency key and stops.</li>
 *   <li>After commit, {@link com.tourledger.payment.application.service.PspWorkKicker} hands it to
 *       {@link com.tourledger.payment.application.service.PaymentProcessor}: lease → call the PSP outside any
 *       transaction → record the outcome + reply event in one transaction.</li>
 *   <li>Lost kicks, crashes and unknown outcomes are picked up by the recovery poller, which asks the PSP for the
 *       status before it would ever call it again.</li>
 * </ol>
 */
package com.tourledger.payment.application.service;
