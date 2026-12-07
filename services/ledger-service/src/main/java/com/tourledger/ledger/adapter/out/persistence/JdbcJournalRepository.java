package com.tourledger.ledger.adapter.out.persistence;

import com.tourledger.kernel.money.Money;
import com.tourledger.ledger.application.port.in.LedgerQueries.AccountBalance;
import com.tourledger.ledger.application.port.out.JournalRepository;
import com.tourledger.ledger.domain.model.Account;
import com.tourledger.ledger.domain.model.EntryType;
import com.tourledger.ledger.domain.model.JournalEntry;
import com.tourledger.ledger.domain.model.Posting;
import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Insert-only. There is no update or delete method on purpose, and the database refuses them anyway.
 * Balance is checked at COMMIT by a deferred trigger, so a bug here fails the transaction instead of the books.
 */
@Repository
class JdbcJournalRepository implements JournalRepository {

    private final JdbcClient jdbc;

    JdbcJournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean append(JournalEntry e) {
        int inserted = jdbc.sql("""
                        INSERT INTO journal_entry (id, source_key, entry_type, source_event_id, booking_id,
                                                   external_reference, business_date, description)
                        VALUES (:id, :sourceKey, :type, :eventId, :bookingId, :ref, :date, :description)
                        ON CONFLICT (source_key) DO NOTHING
                        """)
                .param("id", e.id())
                .param("sourceKey", e.sourceKey())
                .param("type", e.type().name())
                .param("eventId", e.sourceEventId())
                .param("bookingId", e.bookingId())
                .param("ref", e.externalReference())
                .param("date", e.businessDate())
                .param("description", e.description())
                .update();
        if (inserted == 0) {
            return false;
        }
        for (Posting p : e.postings()) {
            jdbc.sql("""
                            INSERT INTO posting (journal_entry_id, account_code, amount_minor, currency, supplier_id)
                            VALUES (:entry, :account, :amount, :currency, :supplier)
                            """)
                    .param("entry", e.id())
                    .param("account", p.account().code())
                    .param("amount", p.amount().amountMinor())
                    .param("currency", p.amount().currencyCode())
                    .param("supplier", p.supplierId())
                    .update();
        }
        return true;
    }

    @Override
    public List<JournalEntry> findByBooking(UUID bookingId) {
        Map<UUID, List<Posting>> postings = jdbc.sql("""
                        SELECT p.journal_entry_id, p.account_code, p.amount_minor, p.currency, p.supplier_id
                          FROM posting p JOIN journal_entry e ON e.id = p.journal_entry_id
                         WHERE e.booking_id = :bookingId ORDER BY p.id
                        """)
                .param("bookingId", bookingId)
                .query((rs, i) -> Map.entry(rs.getObject("journal_entry_id", UUID.class), new Posting(
                        Account.ofCode(rs.getString("account_code")),
                        Money.ofMinor(rs.getLong("amount_minor"), rs.getString("currency")),
                        rs.getString("supplier_id"))))
                .list().stream()
                .collect(Collectors.groupingBy(Map.Entry::getKey, LinkedHashMap::new,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        return jdbc.sql("SELECT * FROM journal_entry WHERE booking_id = :bookingId ORDER BY recorded_at, source_key")
                .param("bookingId", bookingId)
                .query((rs, i) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new JournalEntry(id, rs.getString("source_key"), EntryType.valueOf(rs.getString("entry_type")),
                            rs.getObject("source_event_id", UUID.class), rs.getObject("booking_id", UUID.class),
                            rs.getString("external_reference"), rs.getObject("business_date", LocalDate.class),
                            rs.getString("description"), postings.getOrDefault(id, List.of()));
                })
                .list();
    }

    @Override
    public List<AccountBalance> balances() {
        return jdbc.sql("""
                        SELECT a.code, a.name, a.type, p.currency, sum(p.amount_minor) AS balance
                          FROM posting p JOIN account a ON a.code = p.account_code
                         GROUP BY a.code, a.name, a.type, p.currency
                         ORDER BY a.code, p.currency
                        """)
                .query((rs, i) -> new AccountBalance(rs.getString("code"), rs.getString("name"), rs.getString("type"),
                        rs.getString("currency"), rs.getLong("balance")))
                .list();
    }

    @Override
    public Map<String, Long> trialBalance(LocalDate date) {
        var sql = date == null
                ? jdbc.sql("SELECT currency, sum(amount_minor) AS total FROM posting GROUP BY currency ORDER BY currency")
                : jdbc.sql("""
                        SELECT p.currency, sum(p.amount_minor) AS total
                          FROM posting p JOIN journal_entry e ON e.id = p.journal_entry_id
                         WHERE e.business_date = :date
                         GROUP BY p.currency ORDER BY p.currency
                        """).param("date", date);
        Map<String, Long> totals = new LinkedHashMap<>();
        sql.query((rs, i) -> Map.entry(rs.getString("currency"), rs.getLong("total"))).list()
                .forEach(t -> totals.put(t.getKey(), t.getValue()));
        return totals;
    }

    @Override
    public List<CashMovement> pspCashMovements(LocalDate date) {
        return jdbc.sql("""
                        SELECT e.external_reference, p.amount_minor, p.currency
                          FROM journal_entry e JOIN posting p ON p.journal_entry_id = e.id
                         WHERE e.business_date = :date
                           AND e.entry_type IN ('PAYMENT_CAPTURED', 'PAYMENT_REFUNDED')
                           AND p.account_code = :cash
                         ORDER BY e.recorded_at
                        """)
                .param("date", date)
                .param("cash", Account.CASH.code())
                .query((rs, i) -> new CashMovement(rs.getString("external_reference"), rs.getLong("amount_minor"),
                        rs.getString("currency")))
                .list();
    }
}
