/**
 * Fault injection that mimics real supplier misbehaviour at the HTTP edge: latency, outages (503), slow responses
 * past the caller's timeout, and "committed but the response was lost". Configurable per supplier type at runtime
 * (PUT /api/v1/admin/simulation) so chaos and load tests can switch it on and off.
 */
package com.tourledger.supplier.adapter.in.web.simulation;
