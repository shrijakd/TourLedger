package com.tourledger.tools.invariants;

import com.tourledger.tools.invariants.Snapshot.Booking;
import com.tourledger.tools.invariants.Snapshot.Expectations;
import com.tourledger.tools.invariants.Snapshot.Hold;
import com.tourledger.tools.invariants.Snapshot.InventoryDrift;
import com.tourledger.tools.invariants.Snapshot.JournalEntry;
import com.tourledger.tools.invariants.Snapshot.Line;
import com.tourledger.tools.invariants.Snapshot.Notification;
import com.tourledger.tools.invariants.Snapshot.Payment;
import com.tourledger.tools.invariants.Snapshot.PspTransaction;
import com.tourledger.tools.invariants.Snapshot.Refund;
import com.tourledger.tools.invariants.Snapshot.Saga;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each test starts from one healthy CONFIRMED booking (every invariant holds) and breaks exactly one thing, the way
 * a real bug would. The checker must name that invariant and nothing else.
 */
class InvariantsTest {

    private static final long SELL = 26_000;

    @Test
    void aHealthyConfirmedBookingPasses() {
        assertThat(Invariants.evaluate(new World().snapshot())).isEmpty();
    }

    @Test
    void aSecondCaptureForTheSameBookingIsADoubleCharge() {
        World w = new World();
        w.payment("pay-2", "CAPTURED");                                  // a retry that used a NEW key
        w.psp.put("pay-2", new PspTransaction("pay-2", "CHARGE", "CAPTURED", SELL, "psp_ch_2"));

        assertThat(Invariants.evaluate(w.snapshot())).filteredOn(v -> v.kind() == Violation.Kind.SAFETY)
                .extracting(Violation::invariant)
                .containsExactlyInAnyOrder(Invariants.ONE_CHARGE_PER_BOOKING, Invariants.MONEY_MATCHES_OUTCOME);
    }

    @Test
    void anAcknowledgedBookingThatDoesNotExistIsLost() {
        World w = new World();
        w.expectations = Optional.of(new Expectations("r1", 2, 0, 0));   // told 202 twice, one booking found

        assertThat(names(w)).containsExactly(Invariants.ACKNOWLEDGED_BOOKINGS_EXIST);
    }

    @Test
    void unknownRequestsMayOrMayNotHaveBeenCommitted() {
        World w = new World();
        w.expectations = Optional.of(new Expectations("r1", 0, 1, 0));   // every attempt timed out, but it was saved

        assertThat(Invariants.evaluate(w.snapshot())).isEmpty();
    }

    @Test
    void aConfirmedBookingWhoseSupplierStillOnlyHoldsIsPartial() {
        World w = new World();
        w.holds.put(w.holdKey(), new Hold(w.holdKey(), "HELD", 2));

        assertThat(names(w)).containsExactly(Invariants.CONFIRMED_IS_PAID_AND_HELD);
    }

    @Test
    void aFailedBookingMustNotKeepARoomOrMoney() {
        World w = new World().failed();
        w.holds.put(w.holdKey(), new Hold(w.holdKey(), "HELD", 2));      // compensation "forgot" the release

        assertThat(names(w)).contains(Invariants.FAILED_HOLDS_NOTHING);
    }

    @Test
    void aFailedBookingWithACaptureAndNoRefundKeptTheMoney() {
        World w = new World().failed();
        w.payment("pay-1", "CAPTURED");
        w.psp.put("pay-1", new PspTransaction("pay-1", "CHARGE", "CAPTURED", SELL, "psp_ch_1"));

        assertThat(names(w)).contains(Invariants.MONEY_MATCHES_OUTCOME);
    }

    @Test
    void aRefundedFailedBookingIsSettled() {
        World w = new World().failed();
        w.payment("pay-1", "REFUNDED");
        w.psp.put("pay-1", new PspTransaction("pay-1", "CHARGE", "CAPTURED", SELL, "psp_ch_1"));
        w.refunds.put(w.bookingId, List.of(new Refund(UUID.randomUUID(), UUID.randomUUID(), "ref-1", "SUCCEEDED", SELL)));
        w.psp.put("ref-1", new PspTransaction("ref-1", "REFUND", "REFUNDED", SELL, "psp_rf_1"));
        w.journal.put(w.bookingId, List.of(entry("PAYMENT_CAPTURED", SELL), entry("PAYMENT_REFUNDED", -SELL)));

        assertThat(Invariants.evaluate(w.snapshot())).isEmpty();
    }

    @Test
    void aLedgerThatHasNotCaughtUpYetIsLivenessNotSafety() {
        World w = new World();
        w.journal.put(w.bookingId, List.of(entry("PAYMENT_CAPTURED", SELL)));     // BookingConfirmed not consumed yet

        assertThat(names(w)).containsExactly(Invariants.LEDGER_CAUGHT_UP);
        assertThat(kinds(w)).containsOnly(Violation.Kind.LIVENESS);
    }

    @Test
    void theSameFactBookedTwiceIsADuplicate() {
        World w = new World();
        w.journal.put(w.bookingId, List.of(entry("PAYMENT_CAPTURED", SELL), entry("PAYMENT_CAPTURED", SELL),
                entry("BOOKING_CONFIRMED", 0)));

        assertThat(names(w)).containsExactly(Invariants.LEDGER_NO_DUPLICATES);
    }

    @Test
    void anUnbalancedLedgerIsReportedPerCurrency() {
        World w = new World();
        w.trialBalance.put("EUR", 1L);

        assertThat(names(w)).containsExactly(Invariants.LEDGER_BALANCES);
    }

    @Test
    void theCustomerMustNotGetTheSameEmailTwice() {
        World w = new World();
        w.notifications.put(w.bookingId, List.of(new Notification("BOOKING_RECEIVED", "SENT"),
                new Notification("BOOKING_CONFIRMED", "SENT"), new Notification("BOOKING_CONFIRMED", "SENT")));

        assertThat(names(w)).containsExactly(Invariants.NO_DUPLICATE_NOTIFICATIONS);
    }

    @Test
    void inventoryCountersMustMatchTheirHolds() {
        World w = new World();
        w.drift.add(new InventoryDrift("HTL-PAR-001", "DBL-STD", LocalDate.of(2027, 5, 3), 3, 2, 0, 0));

        assertThat(names(w)).containsExactly(Invariants.INVENTORY_CONSERVED);
    }

    @Test
    void aBookingStillInFlightOnlyWaits() {
        World w = new World();
        w.booking = new Booking(w.bookingId, "PENDING", "CHARGE_REQUESTED", null, SELL, null, w.now, w.now);
        w.journal.clear();
        w.notifications.put(w.bookingId, List.of(new Notification("BOOKING_RECEIVED", "SENT")));
        w.holds.put(w.holdKey(), new Hold(w.holdKey(), "HELD", 2));
        w.payment("pay-1", "PENDING");
        w.psp.clear();

        assertThat(names(w)).containsExactlyInAnyOrder(Invariants.EVERY_BOOKING_FINAL, Invariants.NO_MONEY_IN_DOUBT);
        assertThat(kinds(w)).containsOnly(Violation.Kind.LIVENESS);
    }

    @Test
    void aCancelledBookingKeepsOnlyThePenalty() {
        World w = new World();
        w.booking = new Booking(w.bookingId, "CANCELLED", "REFUNDED", null, SELL, 20_000L, w.now, w.now);
        w.holds.put(w.holdKey(), new Hold(w.holdKey(), "RELEASED", 2));
        w.lines.put(w.bookingId, List.of(new Line(w.lineId, "RELEASED", 2)));
        w.refunds.put(w.bookingId, List.of(new Refund(UUID.randomUUID(), UUID.randomUUID(), "ref-1", "SUCCEEDED", 20_000)));
        w.psp.put("ref-1", new PspTransaction("ref-1", "REFUND", "REFUNDED", 20_000, "psp_rf_1"));
        w.journal.put(w.bookingId, List.of(entry("PAYMENT_CAPTURED", SELL), entry("BOOKING_CONFIRMED", 0),
                entry("PAYMENT_REFUNDED", -20_000)));

        assertThat(Invariants.evaluate(w.snapshot())).isEmpty();
    }

    @Test
    void parkedDeadLettersAndOrphanPspMoneyAreReported() {
        World w = new World();
        w.parked.put("notification-service", 1L);
        w.orphans = 1;

        assertThat(names(w)).containsExactlyInAnyOrder(Invariants.NO_PARKED_DEAD_LETTERS,
                Invariants.NO_ORPHAN_PSP_TRANSACTIONS);
    }

    private static List<String> names(World w) {
        return Invariants.evaluate(w.snapshot()).stream().map(Violation::invariant).distinct().toList();
    }

    private static List<Violation.Kind> kinds(World w) {
        return Invariants.evaluate(w.snapshot()).stream().map(Violation::kind).toList();
    }

    private static JournalEntry entry(String type, long cash) {
        return new JournalEntry(UUID.randomUUID(), type, "psp", cash);
    }

    /** One CONFIRMED booking with a confirmed hold, one capture, a booked ledger and both e-mails sent. */
    private static final class World {
        final Instant now = Instant.parse("2026-12-07T10:00:00Z");
        final UUID bookingId = UUID.randomUUID();
        final UUID lineId = UUID.randomUUID();
        final Saga saga = new Saga(UUID.randomUUID(), "COMPLETED");
        Booking booking = new Booking(bookingId, "CONFIRMED", "CAPTURED", null, SELL, null, now, now.plusMillis(900));
        final Map<UUID, List<Line>> lines = new HashMap<>(Map.of(bookingId, List.of(new Line(lineId, "CONFIRMED", 2))));
        final Map<String, Hold> holds = new HashMap<>();
        final List<InventoryDrift> drift = new ArrayList<>();
        final Map<UUID, List<Payment>> payments = new HashMap<>();
        final Map<UUID, List<Refund>> refunds = new HashMap<>();
        final Map<String, PspTransaction> psp = new HashMap<>();
        final Map<UUID, List<JournalEntry>> journal = new HashMap<>();
        final Map<String, Long> trialBalance = new TreeMap<>(Map.of("EUR", 0L));
        final Map<UUID, List<Notification>> notifications = new HashMap<>();
        final Map<String, Long> parked = new TreeMap<>();
        long orphans;
        Optional<Expectations> expectations = Optional.of(new Expectations("r1", 1, 0, 0));

        World() {
            holds.put(holdKey(), new Hold(holdKey(), "CONFIRMED", 2));
            payment("pay-1", "CAPTURED");
            psp.put("pay-1", new PspTransaction("pay-1", "CHARGE", "CAPTURED", SELL, "psp_ch_1"));
            journal.put(bookingId, List.of(entry("PAYMENT_CAPTURED", SELL), entry("BOOKING_CONFIRMED", 0)));
            notifications.put(bookingId, List.of(new Notification("BOOKING_RECEIVED", "SENT"),
                    new Notification("BOOKING_CONFIRMED", "SENT")));
        }

        /** The supplier refused: lines released, nothing charged, customer told. */
        World failed() {
            booking = new Booking(bookingId, "FAILED", "NOT_REQUESTED", "SUPPLIER_REJECTED", SELL, null, now, now);
            lines.put(bookingId, List.of(new Line(lineId, "RELEASED", 2)));
            holds.put(holdKey(), new Hold(holdKey(), "RELEASED", 2));
            payments.clear();
            psp.clear();
            journal.clear();
            notifications.put(bookingId, List.of(new Notification("BOOKING_RECEIVED", "SENT"),
                    new Notification("BOOKING_FAILED", "SENT")));
            return this;
        }

        void payment(String key, String status) {
            payments.computeIfAbsent(bookingId, k -> new ArrayList<>())
                    .removeIf(p -> p.idempotencyKey().equals(key));
            payments.get(bookingId).add(new Payment(UUID.randomUUID(), key, status, SELL, "psp_" + key));
        }

        String holdKey() {
            return saga.holdKey(lineId);
        }

        Snapshot snapshot() {
            return new Snapshot(now, List.of(booking), lines, Map.of(bookingId, saga), holds, drift, payments, refunds,
                    psp, orphans, journal, trialBalance, notifications, parked, expectations);
        }
    }
}
