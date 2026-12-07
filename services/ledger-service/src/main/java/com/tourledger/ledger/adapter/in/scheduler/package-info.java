/**
 * Scheduled jobs: supplier payout run (working days) and daily reconciliation of the previous business date.
 * Payout runs are serialised by a Postgres advisory lock, so every instance may run the scheduler.
 */
package com.tourledger.ledger.adapter.in.scheduler;
