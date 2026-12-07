package com.tourledger.ledger.adapter.out.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tourledger.ledger.application.port.in.ReconcileUseCase.ReconciliationReport;
import com.tourledger.ledger.application.port.out.ReconciliationRepository;
import com.tourledger.ledger.domain.model.Reconciliation.Discrepancy;
import com.tourledger.ledger.domain.model.Reconciliation.DiscrepancyType;
import com.tourledger.ledger.domain.model.Reconciliation.Status;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Every run is kept (history of what we knew when); "the" result of a date is its latest run. */
@Repository
class JdbcReconciliationRepository implements ReconciliationRepository {

    private static final TypeReference<LinkedHashMap<String, Long>> TOTALS = new TypeReference<>() {
    };

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    JdbcReconciliationRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public void save(ReconciliationReport r) {
        jdbc.sql("""
                        INSERT INTO reconciliation_run (id, business_date, status, discrepancy_count, ledger_movements,
                                                        psp_movements, trial_balance, completed_at)
                        VALUES (:id, :date, :status, :count, :ledger, :psp, CAST(:trialBalance AS jsonb), :completedAt)
                        """)
                .param("id", r.runId())
                .param("date", r.businessDate())
                .param("status", r.status().name())
                .param("count", r.discrepancies().size())
                .param("ledger", r.ledgerMovements())
                .param("psp", r.pspMovements())
                .param("trialBalance", write(r.trialBalance()))
                .param("completedAt", Timestamp.from(r.completedAt()))
                .update();
        for (Discrepancy d : r.discrepancies()) {
            jdbc.sql("""
                            INSERT INTO reconciliation_discrepancy (run_id, type, reference, currency,
                                                                    ledger_amount_minor, psp_amount_minor)
                            VALUES (:run, :type, :ref, :currency, :ledger, :psp)
                            """)
                    .param("run", r.runId())
                    .param("type", d.type().name())
                    .param("ref", d.reference())
                    .param("currency", d.currency())
                    .param("ledger", d.ledgerAmountMinor())
                    .param("psp", d.pspAmountMinor())
                    .update();
        }
    }

    @Override
    public Optional<ReconciliationReport> findLatest(LocalDate businessDate) {
        return jdbc.sql("""
                        SELECT * FROM reconciliation_run WHERE business_date = :date
                         ORDER BY completed_at DESC LIMIT 1
                        """)
                .param("date", businessDate)
                .query((rs, i) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new ReconciliationReport(id, rs.getObject("business_date", LocalDate.class),
                            Status.valueOf(rs.getString("status")), rs.getInt("ledger_movements"),
                            rs.getInt("psp_movements"), read(rs.getString("trial_balance")), discrepancies(id),
                            rs.getTimestamp("completed_at").toInstant());
                })
                .optional();
    }

    private List<Discrepancy> discrepancies(UUID runId) {
        return jdbc.sql("SELECT * FROM reconciliation_discrepancy WHERE run_id = :run ORDER BY id")
                .param("run", runId)
                .query((rs, i) -> new Discrepancy(DiscrepancyType.valueOf(rs.getString("type")),
                        rs.getString("reference"), rs.getString("currency"),
                        rs.getObject("ledger_amount_minor", Long.class), rs.getObject("psp_amount_minor", Long.class)))
                .list();
    }

    private String write(Map<String, Long> totals) {
        try {
            return json.writeValueAsString(totals);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Long> read(String totals) {
        try {
            return json.readValue(totals, TOTALS);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
