/**
 * Simulated payment service provider (PSP) with fault injection, standing in for Stripe/Adyen.
 * It keeps its own book of record ({@code psp_simulator_transaction}) and honours idempotency keys like a real
 * PSP. Faults are switched at runtime with {@code PUT /api/v1/admin/psp-simulation}:
 * <ul>
 *   <li>{@code errorRate}: the call fails BEFORE the PSP processes it (outage);</li>
 *   <li>{@code lostResponseRate}: the PSP processes the call, then the response is lost (the double-charge trap);</li>
 *   <li>{@code latency}: added to every call.</li>
 * </ul>
 * Token {@code tok_decline_<code>} is declined with {@code <CODE>}; any other token is captured.
 * The admin controller lives here, not in adapter.in.web, because it controls this adapter and nothing else.
 */
package com.tourledger.payment.adapter.out.psp;
