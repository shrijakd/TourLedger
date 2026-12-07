package com.tourledger.ledger.adapter.out.persistence;

import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.application.port.in.LedgerQueries.SupplierPayable;
import com.tourledger.ledger.application.port.in.RunPayoutsUseCase.PayoutView;
import com.tourledger.ledger.application.port.out.PayablesRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Repository
class JdbcPayablesRepository implements PayablesRepository {

    private final JdbcClient jdbc;

    JdbcPayablesRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void upsertSupplier(String supplierId, String country) {
        jdbc.sql("""
                        INSERT INTO supplier (id, country) VALUES (:id, :country)
                        ON CONFLICT (id) DO UPDATE SET country = coalesce(EXCLUDED.country, supplier.country),
                                                       updated_at = now()
                        """)
                .param("id", supplierId)
                .param("country", country)
                .update();
    }

    @Override
    public void addObligation(UUID bookingId, String supplierId, Money amount, UUID journalEntryId) {
        jdbc.sql("""
                        INSERT INTO supplier_obligation (booking_id, supplier_id, currency, amount_minor, journal_entry_id)
                        VALUES (:bookingId, :supplierId, :currency, :amount, :entry)
                        """)
                .param("bookingId", bookingId)
                .param("supplierId", supplierId)
                .param("currency", amount.currencyCode())
                .param("amount", amount.amountMinor())
                .param("entry", journalEntryId)
                .update();
    }

    @Override
    public void addCancellationAdjustment(UUID bookingId, String supplierId, Money released, UUID journalEntryId) {
        jdbc.sql("""
                        INSERT INTO supplier_obligation (booking_id, supplier_id, currency, kind, amount_minor,
                                                         journal_entry_id)
                        VALUES (:bookingId, :supplierId, :currency, 'CANCELLATION', :amount, :entry)
                        """)
                .param("bookingId", bookingId)
                .param("supplierId", supplierId)
                .param("currency", released.currencyCode())
                .param("amount", -released.amountMinor())
                .param("entry", journalEntryId)
                .update();
    }

    @Override
    public void lockPayoutRun() {
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtext('tourledger.ledger.payout-run'))) AS lock")
                .query(Integer.class).single();
    }

    @Override
    public List<UnpaidObligation> unpaidObligations() {
        return jdbc.sql("""
                        SELECT o.booking_id, o.supplier_id, s.country, o.amount_minor, o.currency
                          FROM supplier_obligation o JOIN supplier s ON s.id = o.supplier_id
                         WHERE o.payout_id IS NULL
                         ORDER BY o.supplier_id, o.currency, o.created_at
                        """)
                .query((rs, i) -> new UnpaidObligation(rs.getObject("booking_id", UUID.class),
                        rs.getString("supplier_id"), rs.getString("country"),
                        Money.ofMinor(rs.getLong("amount_minor"), rs.getString("currency"))))
                .list();
    }

    @Override
    public void insertPayout(PayoutView p, UUID journalEntryId) {
        jdbc.sql("""
                        INSERT INTO payout (id, supplier_id, amount_minor, currency, value_date, run_date, journal_entry_id)
                        VALUES (:id, :supplierId, :amount, :currency, :valueDate, :runDate, :entry)
                        """)
                .param("id", p.payoutId())
                .param("supplierId", p.supplierId())
                .param("amount", p.amount().amountMinor())
                .param("currency", p.amount().currencyCode())
                .param("valueDate", p.valueDate())
                .param("runDate", p.runDate())
                .param("entry", journalEntryId)
                .update();
    }

    @Override
    public int markPaid(String supplierId, String currency, List<UUID> bookingIds, UUID payoutId) {
        return jdbc.sql("""
                        UPDATE supplier_obligation SET payout_id = :payoutId
                         WHERE supplier_id = :supplierId AND currency = :currency AND booking_id IN (:bookingIds)
                           AND payout_id IS NULL
                        """)
                .param("payoutId", payoutId)
                .param("supplierId", supplierId)
                .param("currency", currency)
                .param("bookingIds", bookingIds)
                .update();
    }

    @Override
    public List<SupplierPayable> payables() {
        return jdbc.sql("""
                        SELECT o.supplier_id, s.country, o.currency, sum(o.amount_minor) AS unpaid,
                               count(DISTINCT o.booking_id) AS bookings
                          FROM supplier_obligation o JOIN supplier s ON s.id = o.supplier_id
                         WHERE o.payout_id IS NULL
                         GROUP BY o.supplier_id, s.country, o.currency
                        HAVING sum(o.amount_minor) <> 0
                         ORDER BY o.supplier_id, o.currency
                        """)
                .query((rs, i) -> new SupplierPayable(rs.getString("supplier_id"), rs.getString("country"),
                        rs.getString("currency"), rs.getLong("unpaid"), rs.getInt("bookings")))
                .list();
    }

    @Override
    public List<PayoutView> payouts(String supplierId) {
        String filter = supplierId == null ? "" : "WHERE p.supplier_id = :supplierId";
        var sql = jdbc.sql("""
                SELECT p.id, p.supplier_id, s.country, p.amount_minor, p.currency, p.run_date, p.value_date,
                       ARRAY(SELECT DISTINCT o.booking_id FROM supplier_obligation o WHERE o.payout_id = p.id)
                           AS booking_ids
                  FROM payout p JOIN supplier s ON s.id = p.supplier_id
                """ + filter + " ORDER BY p.created_at DESC LIMIT 200");
        if (supplierId != null) {
            sql = sql.param("supplierId", supplierId);
        }
        return sql.query((rs, i) -> new PayoutView(rs.getObject("id", UUID.class), rs.getString("supplier_id"),
                        rs.getString("country"), Money.ofMinor(rs.getLong("amount_minor"), rs.getString("currency")),
                        rs.getObject("run_date", LocalDate.class), rs.getObject("value_date", LocalDate.class),
                        Arrays.asList((UUID[]) rs.getArray("booking_ids").getArray())))
                .list();
    }
}
