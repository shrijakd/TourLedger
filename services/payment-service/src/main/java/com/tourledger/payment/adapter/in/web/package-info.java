/**
 * Read API: payments of a booking, unresolved PSP work, and the daily settlement report used by ledger
 * reconciliation. Money only moves through Kafka commands from the saga; there is no "charge" endpoint.
 */
package com.tourledger.payment.adapter.in.web;
