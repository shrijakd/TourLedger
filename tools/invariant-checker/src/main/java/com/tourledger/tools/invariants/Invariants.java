package com.tourledger.tools.invariants;

import com.tourledger.tools.invariants.Snapshot.Booking;
import com.tourledger.tools.invariants.Snapshot.Hold;
import com.tourledger.tools.invariants.Snapshot.JournalEntry;
import com.tourledger.tools.invariants.Snapshot.Line;
import com.tourledger.tools.invariants.Snapshot.Notification;
import com.tourledger.tools.invariants.Snapshot.Payment;
import com.tourledger.tools.invariants.Snapshot.PspTransaction;
import com.tourledger.tools.invariants.Snapshot.Refund;
import com.tourledger.tools.invariants.Snapshot.Saga;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The four guarantees of the README (G1 no partial bookings, G2 no lost events, G3 no double charges or effects,
 * G4 money balances), written as checks over what the databases contain. Pure functions over a {@link Snapshot}:
 * unit-tested without a database.
 *
 * <p>The PSP simulator's table is used as the bank statement: it is the money that really moved, whatever our
 * services believe.
 */
public final class Invariants {

    // safety: never, not even for a moment
    public static final String ACKNOWLEDGED_BOOKINGS_EXIST = "acknowledged-bookings-exist";
    public static final String CONFIRMED_IS_PAID_AND_HELD = "confirmed-is-paid-and-held";
    public static final String FAILED_HOLDS_NOTHING = "failed-holds-nothing";
    public static final String ONE_CHARGE_PER_BOOKING = "one-charge-per-booking";
    public static final String MONEY_MATCHES_OUTCOME = "money-matches-outcome";
    public static final String NO_ORPHAN_PSP_TRANSACTIONS = "no-orphan-psp-transactions";
    public static final String INVENTORY_CONSERVED = "inventory-conserved";
    public static final String LEDGER_BALANCES = "ledger-balances";
    public static final String LEDGER_NO_DUPLICATES = "ledger-no-duplicates";
    public static final String NO_DUPLICATE_NOTIFICATIONS = "no-duplicate-notifications";
    // liveness: eventually
    public static final String EVERY_BOOKING_FINAL = "every-booking-final";
    public static final String NO_MONEY_IN_DOUBT = "no-money-in-doubt";
    public static final String LEDGER_CAUGHT_UP = "ledger-caught-up";
    public static final String CUSTOMER_NOTIFIED = "customer-notified";
    public static final String NO_PARKED_DEAD_LETTERS = "no-parked-dead-letters";

    public static final List<String> ALL = List.of(ACKNOWLEDGED_BOOKINGS_EXIST, CONFIRMED_IS_PAID_AND_HELD,
            FAILED_HOLDS_NOTHING, ONE_CHARGE_PER_BOOKING, MONEY_MATCHES_OUTCOME, NO_ORPHAN_PSP_TRANSACTIONS,
            INVENTORY_CONSERVED, LEDGER_BALANCES, LEDGER_NO_DUPLICATES, NO_DUPLICATE_NOTIFICATIONS,
            EVERY_BOOKING_FINAL, NO_MONEY_IN_DOUBT, LEDGER_CAUGHT_UP, CUSTOMER_NOTIFIED, NO_PARKED_DEAD_LETTERS);

    private static final Set<String> MAY_HOLD = Set.of("HOLD_REQUESTED", "HELD", "CONFIRMED");
    private static final Set<String> FAILED_PAYMENT_STATES = Set.of("NOT_REQUESTED", "DECLINED", "REFUNDED");

    private Invariants() {
    }

    public static List<Violation> evaluate(Snapshot s) {
        List<Violation> out = new ArrayList<>();
        acknowledgedBookingsExist(s, out);
        for (Booking b : s.bookings()) {
            BookingFacts f = BookingFacts.of(b, s);
            confirmedIsPaidAndHeld(f, out);
            failedHoldsNothing(f, out);
            oneChargePerBooking(f, out);
            moneyMatchesOutcome(f, out);
            ledger(f, out);
            notifications(f, out);
            everyBookingFinal(f, out);
            noMoneyInDoubt(f, out);
        }
        if (s.orphanPspTransactions() > 0) {
            out.add(Violation.safety(NO_ORPHAN_PSP_TRANSACTIONS, "psp",
                    "%d PSP transaction(s) that no payment or refund asked for", s.orphanPspTransactions()));
        }
        s.inventoryDrift().forEach(d -> out.add(Violation.safety(INVENTORY_CONSERVED,
                d.supplierId() + "/" + d.productCode() + "/" + d.serviceDate(),
                "counters held=%d confirmed=%d, holds say held=%d confirmed=%d",
                d.held(), d.confirmed(), d.heldByHolds(), d.confirmedByHolds())));
        s.trialBalance().forEach((currency, sum) -> {
            if (sum != 0) {
                out.add(Violation.safety(LEDGER_BALANCES, currency, "trial balance is %d, not 0", sum));
            }
        });
        s.parkedDeadLetters().forEach((service, count) -> {
            if (count > 0) {
                out.add(Violation.liveness(NO_PARKED_DEAD_LETTERS, service,
                        "%d message(s) parked in the dead-letter table: events that have not taken effect", count));
            }
        });
        return out;
    }

    /**
     * RPO 0: every booking the client got a 202 for exists. Idempotency keys are unique per k6 iteration and the
     * database holds at most one booking per key, so: accepted <= found <= accepted + unknown (a request whose every
     * attempt failed may still have been committed; the client was never told either way).
     */
    private static void acknowledgedBookingsExist(Snapshot s, List<Violation> out) {
        s.expectations().ifPresent(e -> {
            long found = s.bookings().size();
            if (found < e.accepted()) {
                out.add(Violation.safety(ACKNOWLEDGED_BOOKINGS_EXIST, e.runId(),
                        "client was told 202 for %d bookings, only %d exist", e.accepted(), found));
            } else if (found > e.accepted() + e.unknown()) {
                out.add(Violation.safety(ACKNOWLEDGED_BOOKINGS_EXIST, e.runId(),
                        "%d bookings exist, more than the %d accepted + %d unknown requests", found, e.accepted(),
                        e.unknown()));
            }
        });
    }

    /** G1/G3: CONFIRMED = paid once AND every supplier confirmed the exact quantity. */
    private static void confirmedIsPaidAndHeld(BookingFacts f, List<Violation> out) {
        if (!f.booking.status().equals("CONFIRMED")) {
            return;
        }
        if (!f.booking.paymentStatus().equals("CAPTURED")) {
            out.add(f.safety(CONFIRMED_IS_PAID_AND_HELD, "CONFIRMED with payment %s", f.booking.paymentStatus()));
        }
        for (Line line : f.lines) {
            Hold hold = f.hold(line);
            if (!line.status().equals("CONFIRMED")) {
                out.add(f.safety(CONFIRMED_IS_PAID_AND_HELD, "line %s is %s", line.id(), line.status()));
            } else if (hold == null || !hold.status().equals("CONFIRMED") || hold.quantity() != line.quantity()) {
                out.add(f.safety(CONFIRMED_IS_PAID_AND_HELD, "line %s: supplier hold is %s", line.id(),
                        hold == null ? "missing" : hold.status() + " x" + hold.quantity()));
            }
        }
        if (f.lines.isEmpty()) {
            out.add(f.safety(CONFIRMED_IS_PAID_AND_HELD, "CONFIRMED without lines"));
        }
    }

    /** G1: a failed booking holds no room and no money. */
    private static void failedHoldsNothing(BookingFacts f, List<Violation> out) {
        if (!f.booking.status().equals("FAILED")) {
            return;
        }
        if (!FAILED_PAYMENT_STATES.contains(f.booking.paymentStatus())) {
            out.add(f.safety(FAILED_HOLDS_NOTHING, "FAILED with payment %s", f.booking.paymentStatus()));
        }
        for (Line line : f.lines) {
            Hold hold = f.hold(line);
            if (MAY_HOLD.contains(line.status())) {
                out.add(f.safety(FAILED_HOLDS_NOTHING, "line %s is still %s", line.id(), line.status()));
            } else if (hold != null && (hold.status().equals("HELD") || hold.status().equals("CONFIRMED"))) {
                out.add(f.safety(FAILED_HOLDS_NOTHING, "supplier still has line %s as %s", line.id(), hold.status()));
            }
        }
    }

    /** G3: however often ChargeCustomer was delivered or retried, the PSP captured at most once. */
    private static void oneChargePerBooking(BookingFacts f, List<Violation> out) {
        long liveCharges = f.payments.stream().filter(p -> !p.status().equals("DECLINED")).count();
        long captured = f.pspCharges.stream().filter(t -> t.outcome().equals("CAPTURED")).count();
        if (liveCharges > 1 || captured > 1) {
            out.add(f.safety(ONE_CHARGE_PER_BOOKING, "%d live payment(s), %d PSP capture(s)", liveCharges, captured));
        }
    }

    /** G3/G4: what the customer really paid (PSP: captures minus refunds) is what the booking's outcome says. */
    private static void moneyMatchesOutcome(BookingFacts f, List<Violation> out) {
        if (!f.booking.isFinal()) {
            return;
        }
        long expected = switch (f.booking.status()) {
            case "CONFIRMED" -> f.booking.totalSellMinor();
            case "CANCELLED" -> f.booking.totalSellMinor() - Objects.requireNonNullElse(f.booking.cancellationRefundMinor(), 0L);
            default -> 0L;                                    // FAILED
        };
        if (f.netPspMoney() != expected) {
            out.add(f.safety(MONEY_MATCHES_OUTCOME, "%s: customer paid %d net at the PSP, expected %d",
                    f.booking.status(), f.netPspMoney(), expected));
        }
    }

    /** G4: one journal entry per fact, never two (safety); every fact booked, cash = PSP money (liveness). */
    private static void ledger(BookingFacts f, List<Violation> out) {
        long capturedCharges = f.pspCharges.stream().filter(t -> t.outcome().equals("CAPTURED")).count();
        long refunds = f.pspRefunds.size();
        long capturedEntries = f.entries(e -> e.type().equals("PAYMENT_CAPTURED"));
        long refundEntries = f.entries(e -> e.type().equals("PAYMENT_REFUNDED"));
        long confirmedEntries = f.entries(e -> e.type().equals("BOOKING_CONFIRMED"));
        long expectedConfirmed = f.booking.wasSold() ? 1 : 0;

        if (capturedEntries > capturedCharges || refundEntries > refunds || confirmedEntries > expectedConfirmed) {
            out.add(f.safety(LEDGER_NO_DUPLICATES, "entries captured=%d refunded=%d confirmed=%d for PSP captures=%d "
                    + "refunds=%d, sold=%s", capturedEntries, refundEntries, confirmedEntries, capturedCharges, refunds,
                    f.booking.wasSold()));
            return;
        }
        if (!f.booking.isFinal()) {
            return;
        }
        long cash = f.journal.stream().mapToLong(JournalEntry::cashMinor).sum();
        if (capturedEntries < capturedCharges || refundEntries < refunds || confirmedEntries < expectedConfirmed
                || cash != f.netPspMoney()) {
            out.add(f.liveness(LEDGER_CAUGHT_UP, "ledger has captured=%d refunded=%d confirmed=%d cash=%d, PSP says "
                    + "captures=%d refunds=%d net=%d", capturedEntries, refundEntries, confirmedEntries, cash,
                    capturedCharges, refunds, f.netPspMoney()));
        }
    }

    /** At-least-once delivery must not mean "at least once e-mailed": one notice per booking event, all sent. */
    private static void notifications(BookingFacts f, List<Violation> out) {
        long received = f.notices("BOOKING_RECEIVED");
        long confirmed = f.notices("BOOKING_CONFIRMED");
        long failed = f.notices("BOOKING_FAILED");
        if (received > 1 || confirmed > 1 || failed > 1) {
            out.add(f.safety(NO_DUPLICATE_NOTIFICATIONS, "received=%d confirmed=%d failed=%d", received, confirmed,
                    failed));
            return;
        }
        boolean complete = received == 1
                && (!f.booking.wasSold() || confirmed == 1)
                && (!f.booking.status().equals("FAILED") || failed == 1);
        boolean allSent = f.notifications.stream().allMatch(n -> n.status().equals("SENT"));
        if (f.booking.isFinal() && (!complete || !allSent)) {
            out.add(f.liveness(CUSTOMER_NOTIFIED, "%s: notices %s", f.booking.status(),
                    f.notifications.stream().map(n -> n.type() + "/" + n.status()).toList()));
        }
    }

    private static void everyBookingFinal(BookingFacts f, List<Violation> out) {
        if (!f.booking.isFinal()) {
            out.add(f.liveness(EVERY_BOOKING_FINAL, "still %s (saga %s)", f.booking.status(),
                    f.saga == null ? "missing" : f.saga.status()));
        } else if (f.saga != null && f.saga.status().equals("NEEDS_ATTENTION")) {
            out.add(f.liveness(EVERY_BOOKING_FINAL, "%s but its saga needs attention", f.booking.status()));
        }
    }

    private static void noMoneyInDoubt(BookingFacts f, List<Violation> out) {
        long pending = f.payments.stream().filter(p -> p.status().equals("PENDING")).count()
                + f.refunds.stream().filter(r -> r.status().equals("PENDING")).count();
        if (pending > 0) {
            out.add(f.liveness(NO_MONEY_IN_DOUBT, "%d payment/refund(s) with an unknown outcome", pending));
        }
    }

    /** Everything the snapshot knows about one booking. */
    private record BookingFacts(Booking booking, Saga saga, List<Line> lines, Map<String, Hold> holds,
                                List<Payment> payments, List<Refund> refunds, List<PspTransaction> pspCharges,
                                List<PspTransaction> pspRefunds, List<JournalEntry> journal,
                                List<Notification> notifications) {

        static BookingFacts of(Booking b, Snapshot s) {
            UUID id = b.id();
            List<Payment> payments = s.paymentsByBooking().getOrDefault(id, List.of());
            List<Refund> refunds = s.refundsByBooking().getOrDefault(id, List.of());
            List<PspTransaction> charges = payments.stream().map(p -> s.pspByKey().get(p.idempotencyKey()))
                    .filter(Objects::nonNull).filter(t -> t.kind().equals("CHARGE")).toList();
            List<PspTransaction> pspRefunds = refunds.stream().map(r -> s.pspByKey().get(r.idempotencyKey()))
                    .filter(Objects::nonNull).filter(t -> t.kind().equals("REFUND")).toList();
            return new BookingFacts(b, s.sagaByBooking().get(id), s.linesByBooking().getOrDefault(id, List.of()),
                    s.holdsByKey(), payments, refunds, charges, pspRefunds,
                    s.journalByBooking().getOrDefault(id, List.of()),
                    s.notificationsByBooking().getOrDefault(id, List.of()));
        }

        Hold hold(Line line) {
            return saga == null ? null : holds.get(saga.holdKey(line.id()));
        }

        long netPspMoney() {
            long captured = pspCharges.stream().filter(t -> t.outcome().equals("CAPTURED"))
                    .mapToLong(PspTransaction::amountMinor).sum();
            long refunded = pspRefunds.stream().mapToLong(PspTransaction::amountMinor).sum();
            return captured - refunded;
        }

        long entries(Predicate<JournalEntry> type) {
            return journal.stream().filter(type).count();
        }

        long notices(String type) {
            return notifications.stream().filter(n -> n.type().equals(type)).count();
        }

        Violation safety(String invariant, String detail, Object... args) {
            return Violation.safety(invariant, booking.id(), detail, args);
        }

        Violation liveness(String invariant, String detail, Object... args) {
            return Violation.liveness(invariant, booking.id(), detail, args);
        }
    }
}
