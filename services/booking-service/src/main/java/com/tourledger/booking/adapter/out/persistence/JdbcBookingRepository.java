package com.tourledger.booking.adapter.out.persistence;

import com.tourledger.booking.application.port.out.BookingRepository;
import com.tourledger.booking.domain.model.Booking;
import com.tourledger.booking.domain.model.BookingLine;
import com.tourledger.booking.domain.model.BookingStatus;
import com.tourledger.booking.domain.model.Cancellation;
import com.tourledger.booking.domain.model.CancellationPolicy;
import com.tourledger.booking.domain.model.CancellationQuote;
import com.tourledger.booking.domain.model.CancellationQuote.LinePenalty;
import com.tourledger.booking.domain.model.Ids.BookingId;
import com.tourledger.booking.domain.model.Ids.CustomerId;
import com.tourledger.booking.domain.model.Ids.LineId;
import com.tourledger.booking.domain.model.Ids.SegmentId;
import com.tourledger.booking.domain.model.Ids.TourId;
import com.tourledger.booking.domain.model.LineRequest;
import com.tourledger.booking.domain.model.LineStatus;
import com.tourledger.booking.domain.model.PaymentState;
import com.tourledger.booking.domain.model.SupplierType;
import com.tourledger.kernel.money.Money;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Maps the Booking aggregate (root + lines) to two tables with explicit SQL (ADR-0010).
 * The whole aggregate is guarded by ONE version column on the root: any change to any line bumps it,
 * so two writers can never interleave changes to the same booking.
 */
@Repository
class JdbcBookingRepository implements BookingRepository {

    private final JdbcClient jdbc;
    private final JdbcTemplate jdbcTemplate;

    JdbcBookingRepository(JdbcClient jdbc, JdbcTemplate jdbcTemplate) {
        this.jdbc = jdbc;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void insert(Booking b, String requestKey, String requestHash) {
        jdbc.sql("""
                        INSERT INTO booking (id, tour_id, customer_id, status, failure_reason, currency,
                                             total_sell_minor, total_cost_minor, request_key, request_hash,
                                             payment_method_token, payment_status, version)
                        VALUES (:id, :tourId, :customerId, :status, :failureReason, :currency,
                                :totalSell, :totalCost, :requestKey, :requestHash, :token, :paymentStatus, :version)
                        """)
                .param("id", b.id().value())
                .param("tourId", b.tourId().value())
                .param("customerId", b.customerId().value())
                .param("status", b.status().name())
                .param("failureReason", b.failureReason().orElse(null))
                .param("currency", b.totalSellPrice().currencyCode())
                .param("totalSell", b.totalSellPrice().amountMinor())
                .param("totalCost", b.totalCost().amountMinor())
                .param("requestKey", requestKey)
                .param("requestHash", requestHash)
                .param("token", b.paymentMethodToken())
                .param("paymentStatus", b.payment().name())
                .param("version", b.version())
                .update();

        List<BookingLine> lines = b.lines();
        jdbcTemplate.batchUpdate("""
                        INSERT INTO booking_line (id, booking_id, position, segment_id, supplier_country, supplier_type,
                            supplier_id, product_code, service_date, quantity, unit_cost_minor, unit_sell_minor, currency,
                            free_cancel_wd, penalty_pct, status, hold_reference, supplier_reference, rejection_reason)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, lines, lines.size(), (ps, line) -> {
                    ps.setObject(1, line.id().value());
                    ps.setObject(2, b.id().value());
                    ps.setInt(3, lines.indexOf(line));
                    ps.setObject(4, line.segmentId().value());
                    ps.setString(5, line.supplierCountry());
                    ps.setString(6, line.supplierType().name());
                    ps.setString(7, line.supplierId());
                    ps.setString(8, line.productCode());
                    ps.setObject(9, line.serviceDate());
                    ps.setInt(10, line.quantity());
                    ps.setLong(11, line.unitCost().amountMinor());
                    ps.setLong(12, line.unitSellPrice().amountMinor());
                    ps.setString(13, line.unitCost().currencyCode());
                    ps.setInt(14, line.cancellationPolicy().freeCancellationWorkingDays());
                    ps.setInt(15, line.cancellationPolicy().penaltyPercentAfterDeadline());
                    ps.setString(16, line.status().name());
                    ps.setString(17, line.holdReference());
                    ps.setString(18, line.supplierReference());
                    ps.setString(19, line.rejectionReason());
                });
    }

    @Override
    public Optional<Booking> find(BookingId id) {
        List<LinePenalty> penalties = new ArrayList<>();
        List<BookingLine> lines = jdbc.sql("SELECT * FROM booking_line WHERE booking_id = :id ORDER BY position")
                .param("id", id.value())
                .query((rs, i) -> {
                    String currency = rs.getString("currency");
                    LineRequest request = new LineRequest(
                            new SegmentId(rs.getObject("segment_id", UUID.class)),
                            SupplierType.valueOf(rs.getString("supplier_type")),
                            rs.getString("supplier_id"),
                            rs.getString("product_code"),
                            rs.getObject("service_date", LocalDate.class),
                            rs.getInt("quantity"),
                            Money.ofMinor(rs.getLong("unit_cost_minor"), currency),
                            Money.ofMinor(rs.getLong("unit_sell_minor"), currency),
                            new CancellationPolicy(rs.getInt("free_cancel_wd"), rs.getInt("penalty_pct")));
                    LineId lineId = new LineId(rs.getObject("id", UUID.class));
                    long penalty = rs.getLong("cancellation_penalty_minor");
                    if (!rs.wasNull()) {
                        penalties.add(new LinePenalty(lineId, rs.getObject("free_cancellation_deadline", LocalDate.class),
                                Money.ofMinor(penalty, currency)));
                    }
                    return BookingLine.rehydrate(lineId, request,
                            rs.getString("supplier_country"), LineStatus.valueOf(rs.getString("status")),
                            rs.getString("hold_reference"), rs.getString("supplier_reference"),
                            rs.getString("rejection_reason"));
                })
                .list();

        return jdbc.sql("SELECT * FROM booking WHERE id = :id")
                .param("id", id.value())
                .query((rs, i) -> Booking.rehydrate(id,
                        new TourId(rs.getObject("tour_id", UUID.class)),
                        new CustomerId(rs.getString("customer_id")),
                        BookingStatus.valueOf(rs.getString("status")),
                        rs.getString("failure_reason"),
                        rs.getString("payment_method_token"),
                        PaymentState.valueOf(rs.getString("payment_status")),
                        rs.getObject("payment_id", UUID.class),
                        rs.getString("payment_decline_code"),
                        cancellation(rs, penalties),
                        rs.getLong("version"),
                        lines))
                .optional();
    }

    private static Cancellation cancellation(ResultSet rs, List<LinePenalty> penalties) throws SQLException {
        LocalDate date = rs.getObject("cancellation_date", LocalDate.class);
        if (date == null) {
            return null;
        }
        String currency = rs.getString("currency");
        return new Cancellation(rs.getString("cancellation_reason"), new CancellationQuote(date, List.copyOf(penalties),
                Money.ofMinor(rs.getLong("cancellation_penalty_minor"), currency),
                Money.ofMinor(rs.getLong("cancellation_refund_minor"), currency)));
    }

    @Override
    public List<BookingSummary> findByCustomer(CustomerId customerId, int limit) {
        return jdbc.sql("""
                        SELECT id, tour_id, status, payment_status, currency, total_sell_minor, created_at
                          FROM booking WHERE customer_id = :customerId
                         ORDER BY created_at DESC LIMIT :limit
                        """)
                .param("customerId", customerId.value())
                .param("limit", limit)
                .query((rs, i) -> new BookingSummary(new BookingId(rs.getObject("id", UUID.class)),
                        new TourId(rs.getObject("tour_id", UUID.class)), BookingStatus.valueOf(rs.getString("status")),
                        PaymentState.valueOf(rs.getString("payment_status")),
                        Money.ofMinor(rs.getLong("total_sell_minor"), rs.getString("currency")),
                        rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    @Override
    public void update(Booking b) {
        int rows = jdbc.sql("""
                        UPDATE booking SET status = :status, failure_reason = :failureReason,
                                           payment_status = :paymentStatus, payment_id = :paymentId,
                                           payment_decline_code = :declineCode,
                                           cancellation_reason = :cancelReason, cancellation_date = :cancelDate,
                                           cancellation_penalty_minor = :cancelPenalty,
                                           cancellation_refund_minor = :cancelRefund,
                                           version = version + 1, updated_at = now()
                         WHERE id = :id AND version = :version
                        """)
                .param("status", b.status().name())
                .param("failureReason", b.failureReason().orElse(null))
                .param("paymentStatus", b.payment().name())
                .param("paymentId", b.paymentId().orElse(null))
                .param("declineCode", b.paymentDeclineCode().orElse(null))
                .param("cancelReason", b.cancellation().map(Cancellation::reason).orElse(null))
                .param("cancelDate", b.cancellation().map(c -> c.quote().cancellationDate()).orElse(null))
                .param("cancelPenalty", b.cancellation().map(c -> c.quote().supplierPenalty().amountMinor()).orElse(null))
                .param("cancelRefund", b.cancellation().map(c -> c.customerRefund().amountMinor()).orElse(null))
                .param("id", b.id().value())
                .param("version", b.version())
                .update();
        if (rows == 0) {
            throw new OptimisticLockingFailureException("booking " + b.id() + " was modified concurrently");
        }
        // Root version check passed, so this transaction owns the aggregate: line updates cannot interleave.
        List<BookingLine> lines = b.lines();
        jdbcTemplate.batchUpdate("""
                        UPDATE booking_line SET status = ?, hold_reference = ?, supplier_reference = ?, rejection_reason = ?,
                                                cancellation_penalty_minor = ?, free_cancellation_deadline = ?
                         WHERE id = ?
                        """, lines, lines.size(), (ps, line) -> {
                    LinePenalty penalty = b.cancellation().flatMap(c -> c.quote().lines().stream()
                            .filter(p -> p.lineId().equals(line.id())).findFirst()).orElse(null);
                    ps.setString(1, line.status().name());
                    ps.setString(2, line.holdReference());
                    ps.setString(3, line.supplierReference());
                    ps.setString(4, line.rejectionReason());
                    ps.setObject(5, penalty == null ? null : penalty.penalty().amountMinor(), java.sql.Types.BIGINT);
                    ps.setObject(6, penalty == null ? null : penalty.freeCancellationDeadline(), java.sql.Types.DATE);
                    ps.setObject(7, line.id().value());
                });
    }

    @Override
    public Optional<StoredRequest> findByRequestKey(String requestKey) {
        return jdbc.sql("SELECT id, request_hash FROM booking WHERE request_key = :key")
                .param("key", requestKey)
                .query((rs, i) -> new StoredRequest(new BookingId(rs.getObject("id", UUID.class)),
                        rs.getString("request_hash")))
                .optional();
    }
}
