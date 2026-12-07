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

import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Reads one {@link Snapshot} with plain JDBC, one connection per service database, with each service's own read
 * credentials (database-per-service: there is no cross-database join, the comparison happens here).
 *
 * <p>Order matters: booking database first (see {@link Snapshot}).
 */
final class SnapshotLoader {

    private final CheckerOptions options;

    SnapshotLoader(CheckerOptions options) {
        this.options = options;
    }

    Snapshot load(Optional<Expectations> expectations) throws SQLException {
        Instant takenAt = Instant.now();
        List<Booking> bookings = new ArrayList<>();
        Map<UUID, List<Line>> lines = new HashMap<>();
        Map<UUID, Saga> sagas = new HashMap<>();
        Map<String, Long> parked = new TreeMap<>();
        Instant since;

        try (Connection db = connect("booking")) {
            String scope = options.runId() == null ? "TRUE" : "starts_with(b.request_key, ?)";
            try (PreparedStatement ps = db.prepareStatement("""
                    SELECT b.id, b.status, b.payment_status, b.failure_reason, b.total_sell_minor,
                           b.cancellation_refund_minor, b.created_at, b.updated_at, s.saga_id, s.status AS saga_status
                      FROM booking b LEFT JOIN saga_instance s ON s.booking_id = b.id
                     WHERE %s""".formatted(scope))) {
                if (options.runId() != null) {
                    ps.setString(1, options.runId() + "-");
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID id = rs.getObject("id", UUID.class);
                        long refund = rs.getLong("cancellation_refund_minor");
                        bookings.add(new Booking(id, rs.getString("status"), rs.getString("payment_status"),
                                rs.getString("failure_reason"), rs.getLong("total_sell_minor"),
                                rs.wasNull() ? null : refund, instant(rs, "created_at"), instant(rs, "updated_at")));
                        UUID sagaId = rs.getObject("saga_id", UUID.class);
                        if (sagaId != null) {
                            sagas.put(id, new Saga(sagaId, rs.getString("saga_status")));
                        }
                    }
                }
            }
            since = bookings.stream().map(Booking::createdAt).min(Instant::compareTo).orElse(Instant.EPOCH);
            query(db, "SELECT booking_id, id, status, quantity FROM booking_line WHERE booking_id = ANY(?)",
                    uuids(db, ids(bookings)), rs -> lines.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new Line(rs.getObject(2, UUID.class), rs.getString(3), rs.getInt(4))));
            parked.put("booking-service", parkedSince(db, since));
        }

        List<String> holdKeys = new ArrayList<>();
        lines.forEach((bookingId, bookingLines) -> {
            Saga saga = sagas.get(bookingId);
            if (saga != null) {
                bookingLines.forEach(l -> holdKeys.add(saga.holdKey(l.id())));
            }
        });
        Map<String, Hold> holds = new HashMap<>();
        List<InventoryDrift> drift = new ArrayList<>();
        try (Connection db = connect("supplier")) {
            query(db, "SELECT hold_key, status, quantity FROM hold WHERE hold_key = ANY(?)", texts(db, holdKeys),
                    rs -> holds.put(rs.getString(1), new Hold(rs.getString(1), rs.getString(2), rs.getInt(3))));
            // Global, not per run: every counter must equal what its holds add up to.
            try (PreparedStatement ps = db.prepareStatement("""
                    SELECT i.supplier_id, i.product_code, i.service_date, i.held, coalesce(h.held, 0),
                           i.confirmed, coalesce(h.confirmed, 0)
                      FROM inventory i
                      LEFT JOIN (SELECT supplier_id, product_code, service_date,
                                        sum(quantity) FILTER (WHERE status = 'HELD')      AS held,
                                        sum(quantity) FILTER (WHERE status = 'CONFIRMED') AS confirmed
                                   FROM hold WHERE supplier_id IS NOT NULL
                                  GROUP BY supplier_id, product_code, service_date) h
                        ON h.supplier_id = i.supplier_id AND h.product_code = i.product_code
                       AND h.service_date = i.service_date
                     WHERE i.held <> coalesce(h.held, 0) OR i.confirmed <> coalesce(h.confirmed, 0)
                     LIMIT 1000""");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    drift.add(new InventoryDrift(rs.getString(1), rs.getString(2), rs.getDate(3).toLocalDate(),
                            rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7)));
                }
            }
        }

        Map<UUID, List<Payment>> payments = new HashMap<>();
        Map<UUID, List<Refund>> refunds = new HashMap<>();
        Map<String, PspTransaction> psp = new HashMap<>();
        long orphans;
        try (Connection db = connect("payment")) {
            Array bookingIds = uuids(db, ids(bookings));
            query(db, """
                    SELECT booking_id, id, idempotency_key, status, amount_minor, psp_reference
                      FROM payment WHERE booking_id = ANY(?)""", bookingIds,
                    rs -> payments.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new Payment(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                                    rs.getLong(5), rs.getString(6))));
            query(db, """
                    SELECT booking_id, id, payment_id, idempotency_key, status, amount_minor
                      FROM refund WHERE booking_id = ANY(?)""", bookingIds,
                    rs -> refunds.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new Refund(rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                                    rs.getString(4), rs.getString(5), rs.getLong(6))));
            List<String> keys = new ArrayList<>();
            payments.values().forEach(ps -> ps.forEach(p -> keys.add(p.idempotencyKey())));
            refunds.values().forEach(rs -> rs.forEach(r -> keys.add(r.idempotencyKey())));
            query(db, """
                    SELECT idempotency_key, kind, outcome, amount_minor, psp_reference
                      FROM psp_simulator_transaction WHERE idempotency_key = ANY(?)""", texts(db, keys),
                    rs -> psp.put(rs.getString(1), new PspTransaction(rs.getString(1), rs.getString(2),
                            rs.getString(3), rs.getLong(4), rs.getString(5))));
            // Money that moved at the PSP without any payment or refund of ours asking for it (global).
            orphans = single(db, """
                    SELECT count(*) FROM psp_simulator_transaction t
                     WHERE (t.kind = 'CHARGE' AND NOT EXISTS (SELECT 1 FROM payment p WHERE p.idempotency_key = t.idempotency_key))
                        OR (t.kind = 'REFUND' AND NOT EXISTS (SELECT 1 FROM refund r WHERE r.idempotency_key = t.idempotency_key))""");
            parked.put("payment-service", parkedSince(db, since));
        }

        Map<UUID, List<JournalEntry>> journal = new HashMap<>();
        Map<String, Long> trialBalance = new TreeMap<>();
        try (Connection db = connect("ledger")) {
            query(db, """
                    SELECT e.booking_id, e.id, e.entry_type, e.external_reference,
                           coalesce(sum(p.amount_minor) FILTER (WHERE p.account_code = '1000'), 0)
                      FROM journal_entry e JOIN posting p ON p.journal_entry_id = e.id
                     WHERE e.booking_id = ANY(?)
                     GROUP BY e.id""", uuids(db, ids(bookings)),
                    rs -> journal.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new JournalEntry(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                                    rs.getLong(5))));
            try (PreparedStatement ps = db.prepareStatement(
                    "SELECT currency, sum(amount_minor) FROM posting GROUP BY currency");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    trialBalance.put(rs.getString(1), rs.getLong(2));
                }
            }
            parked.put("ledger-service", parkedSince(db, since));
        }

        Map<UUID, List<Notification>> notifications = new HashMap<>();
        try (Connection db = connect("notification")) {
            query(db, "SELECT booking_id, type, status FROM notification WHERE booking_id = ANY(?)",
                    uuids(db, ids(bookings)),
                    rs -> notifications.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new Notification(rs.getString(2), rs.getString(3))));
            parked.put("notification-service", parkedSince(db, since));
        }

        return new Snapshot(takenAt, bookings, lines, sagas, holds, drift, payments, refunds, psp, orphans, journal,
                trialBalance, notifications, parked, expectations);
    }

    private Connection connect(String service) throws SQLException {
        Connection c = DriverManager.getConnection(options.jdbcUrl(service), options.user(service),
                options.password(service));
        c.setReadOnly(true);
        return c;
    }

    private static long parkedSince(Connection db, Instant since) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT count(*) FROM dead_letter WHERE status = 'PARKED' AND failed_at >= ?")) {
            ps.setTimestamp(1, Timestamp.from(since));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static long single(Connection db, String sql) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void query(Connection db, String sql, Array param, RowHandler handler) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setArray(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    handler.handle(rs);
                }
            }
        }
    }

    private static List<UUID> ids(List<Booking> bookings) {
        return bookings.stream().map(Booking::id).toList();
    }

    private static Array uuids(Connection db, List<UUID> ids) throws SQLException {
        return db.createArrayOf("uuid", ids.toArray());
    }

    private static Array texts(Connection db, List<String> values) throws SQLException {
        return db.createArrayOf("varchar", values.toArray());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    @FunctionalInterface
    private interface RowHandler {
        void handle(ResultSet rs) throws SQLException;
    }
}
