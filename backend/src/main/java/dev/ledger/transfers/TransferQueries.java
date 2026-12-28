package dev.ledger.transfers;

import dev.ledger.common.Currencies;
import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Read model for the Transfers screen and the transfer trace view. */
@Component
public class TransferQueries {

    public record AccountRef(UUID id, String code, String name, String type, String status) {
    }

    public record RiskIndicator(UUID caseId, String status, String severity) {
    }

    public record TransferView(UUID id, String reference, String kind, String state, AccountRef source, AccountRef destination,
                               String currency, int scale, String amountMinor, String memo, String externalReference,
                               String failureCode, String failureDetail, String idempotencyKey, UUID createdById,
                               String createdByName, Instant createdAt, Instant updatedAt, Instant postedAt,
                               Instant reversedAt, RiskIndicator risk, String reconciliation) {
    }

    public record AttemptView(long id, String outcome, String requestHash, String actorName, String requestId, Instant receivedAt) {
    }

    public record RiskCaseView(UUID id, String status, String severity, int ruleVersion, JsonNode findings, Instant createdAt,
                               String decidedByName, Instant decidedAt, String decisionReason, String outcomeDetail) {
    }

    public record HoldView(UUID id, String status, String amountMinor, Instant createdAt, Instant resolvedAt) {
    }

    public record ReconciliationView(String status, String method, UUID statementLineId, int lineNo, String importFileName,
                                     UUID importId, String matchedByName, String reason, Instant matchedAt) {
    }

    private static final String SELECT = """
            SELECT t.*, sa.code AS s_code, sa.name AS s_name, sa.type AS s_type, sa.status AS s_status,
                   da.code AS d_code, da.name AS d_name, da.type AS d_type, da.status AS d_status,
                   u.display_name AS created_by_name,
                   rc.id AS risk_case_id, rc.status AS risk_status, rc.severity AS risk_severity,
                   CASE WHEN rm.id IS NOT NULL THEN 'MATCHED'
                        WHEN EXISTS (SELECT 1 FROM statement_lines sl WHERE sl.workspace_id = t.workspace_id
                                       AND sl.reference = t.reference AND sl.status = 'EXCEPTION') THEN 'EXCEPTION'
                        WHEN t.state IN ('POSTED', 'REVERSED') THEN 'UNRECONCILED'
                        ELSE 'NOT_APPLICABLE' END AS recon_status
              FROM transfers t
              JOIN accounts sa ON sa.id = t.source_account_id
              JOIN accounts da ON da.id = t.destination_account_id
              JOIN users u ON u.id = t.created_by
              LEFT JOIN risk_cases rc ON rc.transfer_id = t.id
              LEFT JOIN reconciliation_matches rm ON rm.transfer_id = t.id
            """;

    private static final Map<String, String> SORTS = Map.of(
            "createdAt", "t.created_at", "amount", "t.amount_minor", "reference", "t.reference", "state", "t.state");

    private final JdbcClient jdbc;
    private final Currencies currencies;
    private final JsonMapper json;

    public TransferQueries(JdbcClient jdbc, Currencies currencies, JsonMapper json) {
        this.jdbc = jdbc;
        this.currencies = currencies;
        this.json = json;
    }

    private TransferView map(ResultSet rs, int n) throws SQLException {
        String ccy = Sql.ccy(rs, "currency");
        UUID caseId = Sql.uuid(rs, "risk_case_id");
        return new TransferView(Sql.uuid(rs, "id"), rs.getString("reference"), rs.getString("kind"), rs.getString("state"),
                new AccountRef(Sql.uuid(rs, "source_account_id"), rs.getString("s_code"), rs.getString("s_name"),
                        rs.getString("s_type"), rs.getString("s_status")),
                new AccountRef(Sql.uuid(rs, "destination_account_id"), rs.getString("d_code"), rs.getString("d_name"),
                        rs.getString("d_type"), rs.getString("d_status")),
                ccy, currencies.scale(ccy), Long.toString(rs.getLong("amount_minor")), rs.getString("memo"),
                rs.getString("external_reference"), rs.getString("failure_code"), rs.getString("failure_detail"),
                rs.getString("idempotency_key"), Sql.uuid(rs, "created_by"), rs.getString("created_by_name"),
                Sql.instant(rs, "created_at"), Sql.instant(rs, "updated_at"), Sql.instant(rs, "posted_at"),
                Sql.instant(rs, "reversed_at"),
                caseId == null ? null : new RiskIndicator(caseId, rs.getString("risk_status"), rs.getString("risk_severity")),
                rs.getString("recon_status"));
    }

    public record Filter(String q, String state, String kind, UUID accountId, String currency, Instant from, Instant to,
                         String risk, String sort, String direction) {
    }

    public PageResult<TransferView> list(UUID workspaceId, Filter f, int page, int size) {
        StringBuilder where = new StringBuilder(" WHERE t.workspace_id = :ws");
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        if (f.q() != null && !f.q().isBlank()) {
            where.append(" AND (t.reference ILIKE :q OR t.external_reference ILIKE :q OR t.memo ILIKE :q OR t.idempotency_key = :exact"
                    + " OR sa.code ILIKE :q OR sa.name ILIKE :q OR da.code ILIKE :q OR da.name ILIKE :q)");
            p.put("q", Sql.like(f.q().trim()));
            p.put("exact", f.q().trim());
        }
        if (f.state() != null && !f.state().isBlank()) {
            where.append(" AND t.state = :state");
            p.put("state", f.state());
        }
        if (f.kind() != null && !f.kind().isBlank()) {
            where.append(" AND t.kind = :kind");
            p.put("kind", f.kind());
        }
        if (f.accountId() != null) {
            where.append(" AND (t.source_account_id = :account OR t.destination_account_id = :account)");
            p.put("account", f.accountId());
        }
        if (f.currency() != null && !f.currency().isBlank()) {
            where.append(" AND t.currency = :ccy");
            p.put("ccy", f.currency());
        }
        if (f.from() != null) {
            where.append(" AND t.created_at >= :from");
            p.put("from", Sql.ts(f.from()));
        }
        if (f.to() != null) {
            where.append(" AND t.created_at < :to");
            p.put("to", Sql.ts(f.to()));
        }
        if ("open".equals(f.risk())) {
            where.append(" AND rc.status = 'OPEN'");
        } else if ("any".equals(f.risk())) {
            where.append(" AND rc.id IS NOT NULL");
        }
        String sortColumn = SORTS.getOrDefault(f.sort() == null ? "createdAt" : f.sort(), "t.created_at");
        String dir = "asc".equalsIgnoreCase(f.direction()) ? "ASC" : "DESC";
        long total = jdbc.sql("""
                        SELECT count(*) FROM transfers t
                          JOIN accounts sa ON sa.id = t.source_account_id
                          JOIN accounts da ON da.id = t.destination_account_id
                          LEFT JOIN risk_cases rc ON rc.transfer_id = t.id""" + where)
                .params(p).query(Long.class).single();
        p.put("limit", size);
        p.put("offset", page * size);
        List<TransferView> items = jdbc.sql(SELECT + where + " ORDER BY " + sortColumn + " " + dir + ", t.id " + dir
                        + " LIMIT :limit OFFSET :offset")
                .params(p).query(this::map).list();
        return new PageResult<>(items, page, size, total);
    }

    public Optional<TransferView> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " WHERE t.workspace_id = :ws AND t.id = :id")
                .param("ws", workspaceId).param("id", id).query(this::map).optional();
    }

    public List<AttemptView> attempts(UUID workspaceId, UUID transferId) {
        return jdbc.sql("""
                        SELECT a.id, a.outcome, a.request_hash, u.display_name, a.request_id, a.received_at
                          FROM transfer_attempts a JOIN users u ON u.id = a.actor_user_id
                         WHERE a.workspace_id = :ws AND a.transfer_id = :t ORDER BY a.id
                        """)
                .param("ws", workspaceId).param("t", transferId)
                .query((rs, n) -> new AttemptView(rs.getLong("id"), rs.getString("outcome"), rs.getString("request_hash"),
                        rs.getString("display_name"), rs.getString("request_id"), Sql.instant(rs, "received_at")))
                .list();
    }

    public Optional<RiskCaseView> riskCase(UUID workspaceId, UUID transferId) {
        return jdbc.sql("""
                        SELECT rc.*, u.display_name FROM risk_cases rc LEFT JOIN users u ON u.id = rc.decided_by
                         WHERE rc.workspace_id = :ws AND rc.transfer_id = :t
                        """)
                .param("ws", workspaceId).param("t", transferId)
                .query((rs, n) -> new RiskCaseView(Sql.uuid(rs, "id"), rs.getString("status"), rs.getString("severity"),
                        rs.getInt("rule_version"), json.readTree(rs.getString("findings")), Sql.instant(rs, "created_at"),
                        rs.getString("display_name"), Sql.instant(rs, "decided_at"), rs.getString("decision_reason"),
                        rs.getString("outcome_detail")))
                .optional();
    }

    public Optional<HoldView> hold(UUID workspaceId, UUID transferId) {
        return jdbc.sql("SELECT * FROM holds WHERE workspace_id = :ws AND transfer_id = :t")
                .param("ws", workspaceId).param("t", transferId)
                .query((rs, n) -> new HoldView(Sql.uuid(rs, "id"), rs.getString("status"), Long.toString(rs.getLong("amount_minor")),
                        Sql.instant(rs, "created_at"), Sql.instant(rs, "resolved_at")))
                .optional();
    }

    public Optional<ReconciliationView> reconciliation(UUID workspaceId, UUID transferId, String reference) {
        Optional<ReconciliationView> matched = jdbc.sql("""
                        SELECT m.method, m.reason, m.created_at, sl.id AS line_id, sl.line_no, si.file_name, si.id AS import_id,
                               u.display_name
                          FROM reconciliation_matches m
                          JOIN statement_lines sl ON sl.id = m.statement_line_id
                          JOIN statement_imports si ON si.id = sl.import_id
                          LEFT JOIN users u ON u.id = m.matched_by
                         WHERE m.workspace_id = :ws AND m.transfer_id = :t
                        """)
                .param("ws", workspaceId).param("t", transferId)
                .query((rs, n) -> new ReconciliationView("MATCHED", rs.getString("method"), Sql.uuid(rs, "line_id"),
                        rs.getInt("line_no"), rs.getString("file_name"), Sql.uuid(rs, "import_id"), rs.getString("display_name"),
                        rs.getString("reason"), Sql.instant(rs, "created_at")))
                .optional();
        if (matched.isPresent()) {
            return matched;
        }
        return jdbc.sql("""
                        SELECT sl.id AS line_id, sl.line_no, sl.exception_code, si.file_name, si.id AS import_id
                          FROM statement_lines sl JOIN statement_imports si ON si.id = sl.import_id
                         WHERE sl.workspace_id = :ws AND sl.reference = :ref AND sl.status = 'EXCEPTION'
                         ORDER BY si.created_at DESC LIMIT 1
                        """)
                .param("ws", workspaceId).param("ref", reference)
                .query((rs, n) -> new ReconciliationView("EXCEPTION", rs.getString("exception_code"), Sql.uuid(rs, "line_id"),
                        rs.getInt("line_no"), rs.getString("file_name"), Sql.uuid(rs, "import_id"), null, null, null))
                .optional();
    }
}
