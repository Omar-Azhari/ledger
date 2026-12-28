package dev.ledger.ledger;

import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Recomputes ledger invariants from the immutable journal and compares them with the
 * projection. Used by the Overview health strip, {@code GET /integrity}, the scheduled check and
 * the {@code verify} command. A healthy ledger returns zero in every count.
 */
@Service
public class IntegrityService {

    public record Drift(UUID accountId, String code, String projectedPosted, String journalPosted, String projectedHeld,
                        String activeHeld) {
    }

    public record CurrencyBalance(String currency, String debitsMinor, String creditsMinor, boolean balanced) {
    }

    public record Report(Instant checkedAt, long journals, long lines, long unbalancedJournals, long projectionDrift,
                         List<Drift> driftSamples, List<CurrencyBalance> trialBalance, long negativeBalances,
                         long orphanPostedTransfers, boolean healthy) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    public IntegrityService(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Report check(UUID workspaceId) {
        String wsFilter = workspaceId == null ? "" : " WHERE workspace_id = :ws";
        var p = new java.util.HashMap<String, Object>();
        if (workspaceId != null) {
            p.put("ws", workspaceId);
        }
        long journals = jdbc.sql("SELECT count(*) FROM journal_transactions" + wsFilter).params(p).query(Long.class).single();
        long lines = jdbc.sql("SELECT count(*) FROM journal_lines" + wsFilter).params(p).query(Long.class).single();
        long unbalanced = jdbc.sql("SELECT count(*) FROM ledger_unbalanced_journals" + wsFilter).params(p).query(Long.class).single();
        long drift = jdbc.sql("SELECT count(*) FROM ledger_projection_drift" + wsFilter).params(p).query(Long.class).single();
        List<Drift> samples = jdbc.sql("SELECT * FROM ledger_projection_drift" + wsFilter + " LIMIT 10").params(p)
                .query((rs, n) -> new Drift(Sql.uuid(rs, "account_id"), rs.getString("code"),
                        Long.toString(rs.getLong("projected_posted")), Long.toString(rs.getLong("journal_posted")),
                        Long.toString(rs.getLong("projected_held")), Long.toString(rs.getLong("active_held"))))
                .list();
        List<CurrencyBalance> trial = jdbc.sql("""
                        SELECT currency,
                               coalesce(sum(amount_minor) FILTER (WHERE side = 'DEBIT'), 0) AS debits,
                               coalesce(sum(amount_minor) FILTER (WHERE side = 'CREDIT'), 0) AS credits
                          FROM journal_lines""" + wsFilter + " GROUP BY currency ORDER BY currency")
                .params(p)
                .query((rs, n) -> new CurrencyBalance(Sql.ccy(rs, "currency"), rs.getBigDecimal("debits").toPlainString(),
                        rs.getBigDecimal("credits").toPlainString(),
                        rs.getBigDecimal("debits").compareTo(rs.getBigDecimal("credits")) == 0))
                .list();
        long negative = jdbc.sql("SELECT count(*) FROM account_balances WHERE NOT allow_negative AND (posted_minor < 0 OR posted_minor - held_minor < 0)"
                        + (workspaceId == null ? "" : " AND workspace_id = :ws"))
                .params(p).query(Long.class).single();
        long orphan = jdbc.sql("""
                        SELECT count(*) FROM transfers t
                         WHERE t.state IN ('POSTED', 'REVERSED')
                           AND NOT EXISTS (SELECT 1 FROM journal_transactions j WHERE j.transfer_id = t.id AND j.kind IN ('FUNDING', 'TRANSFER'))
                        """ + (workspaceId == null ? "" : " AND t.workspace_id = :ws"))
                .params(p).query(Long.class).single();
        boolean healthy = unbalanced == 0 && drift == 0 && negative == 0 && orphan == 0
                && trial.stream().allMatch(CurrencyBalance::balanced);
        return new Report(clock.instant(), journals, lines, unbalanced, drift, samples, trial, negative, orphan, healthy);
    }
}
