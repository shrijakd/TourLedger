package com.tourledger.tools.invariants;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What every service database said at one moment, for the bookings of one run. Loaded booking database first: a
 * booking that is final there was final before anything downstream was read, so its payment, holds and refunds
 * (which the saga waits for) are already settled in the later reads; only the asynchronous consumers (ledger,
 * notifications) may lag, and those are liveness checks.
 */
public record Snapshot(
        Instant takenAt,
        List<Booking> bookings,
        Map<UUID, List<Line>> linesByBooking,
        Map<UUID, Saga> sagaByBooking,
        Map<String, Hold> holdsByKey,
        List<InventoryDrift> inventoryDrift,
        Map<UUID, List<Payment>> paymentsByBooking,
        Map<UUID, List<Refund>> refundsByBooking,
        Map<String, PspTransaction> pspByKey,
        long orphanPspTransactions,
        Map<UUID, List<JournalEntry>> journalByBooking,
        Map<String, Long> trialBalance,
        Map<UUID, List<Notification>> notificationsByBooking,
        Map<String, Long> parkedDeadLetters,
        Optional<Expectations> expectations) {

    public record Booking(UUID id, String status, String paymentStatus, String failureReason, long totalSellMinor,
                          Long cancellationRefundMinor, Instant createdAt, Instant updatedAt) {

        public boolean isFinal() {
            return status.equals("CONFIRMED") || status.equals("FAILED") || status.equals("CANCELLED");
        }

        /** CONFIRMED now, or confirmed once and cancelled since: the booking was sold. */
        public boolean wasSold() {
            return status.equals("CONFIRMED") || status.equals("CANCELLING") || status.equals("CANCELLED");
        }
    }

    public record Line(UUID id, String status, int quantity) {
    }

    public record Saga(UUID sagaId, String status) {

        /** Same rule as booking-service's SagaInstance.holdKey: one idempotency key per saga and line. */
        public String holdKey(UUID lineId) {
            return sagaId + ":" + lineId;
        }
    }

    public record Hold(String key, String status, int quantity) {
    }

    /** An inventory row whose counters disagree with the holds that produced them. */
    public record InventoryDrift(String supplierId, String productCode, LocalDate serviceDate,
                                 long held, long heldByHolds, long confirmed, long confirmedByHolds) {
    }

    public record Payment(UUID id, String idempotencyKey, String status, long amountMinor, String pspReference) {
    }

    public record Refund(UUID id, UUID paymentId, String idempotencyKey, String status, long amountMinor) {
    }

    /** The PSP's own record: the money that really moved. kind CHARGE (CAPTURED/DECLINED) or REFUND (REFUNDED). */
    public record PspTransaction(String key, String kind, String outcome, long amountMinor, String pspReference) {
    }

    /** {@code cashMinor}: the entry's postings on account 1000 (cash at the PSP), signed (debit +). */
    public record JournalEntry(UUID id, String type, String externalReference, long cashMinor) {
    }

    public record Notification(String type, String status) {
    }

    /** What the load generator was told (k6 handleSummary). */
    public record Expectations(String runId, long accepted, long unknown, long rejected) {
    }
}
