package dev.ledger.accounts;

import dev.ledger.common.Ids;
import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AccountRepository {

    public record AccountRow(UUID id, UUID workspaceId, String code, String name, String type, String normalSide,
                             String currency, String status, boolean allowNegative, boolean systemAccount,
                             String statusReason, Instant statusChangedAt, Instant createdAt,
                             long postedMinor, long heldMinor, Instant lastActivityAt) {
        public long availableMinor() {
            return postedMinor - heldMinor;
        }
    }

    public record EntryRow(UUID lineId, UUID journalId, String journalReference, String journalKind, Instant postedAt,
                           String description, UUID transferId, String transferReference, String side,
                           long amountMinor, long runningMinor, String counterpartyCode, String counterpartyName) {
    }

    private static final String SELECT = """
            SELECT a.*, b.posted_minor, b.held_minor,
                   (SELECT max(j.posted_at) FROM journal_lines l JOIN journal_transactions j ON j.id = l.journal_id
                     WHERE l.account_id = a.id) AS last_activity_at
              FROM accounts a JOIN account_balances b ON b.account_id = a.id
            """;

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static AccountRow map(ResultSet rs, int n) throws SQLException {
        return new AccountRow(Sql.uuid(rs, "id"), Sql.uuid(rs, "workspace_id"), rs.getString("code"), rs.getString("name"),
                rs.getString("type"), rs.getString("normal_side"), Sql.ccy(rs, "currency"), rs.getString("status"),
                rs.getBoolean("allow_negative"), rs.getBoolean("system_account"), rs.getString("status_reason"),
                Sql.instant(rs, "status_changed_at"), Sql.instant(rs, "created_at"), rs.getLong("posted_minor"),
                rs.getLong("held_minor"), Sql.instant(rs, "last_activity_at"));
    }

    public Optional<AccountRow> find(UUID workspaceId, UUID id) {
        return jdbc.sql(SELECT + " WHERE a.workspace_id = :ws AND a.id = :id")
                .param("ws", workspaceId).param("id", id)
                .query(AccountRepository::map).optional();
    }

    public Optional<AccountRow> findFunding(UUID workspaceId, String currency) {
        return jdbc.sql(SELECT + " WHERE a.workspace_id = :ws AND a.type = 'FUNDING' AND a.currency = :ccy")
                .param("ws", workspaceId).param("ccy", currency)
                .query(AccountRepository::map).optional();
    }

    public List<AccountRow> list(UUID workspaceId, String q, String status, String currency, String type) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE a.workspace_id = :ws");
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        if (q != null && !q.isBlank()) {
            sql.append(" AND (a.name ILIKE :q OR a.code ILIKE :q)");
            p.put("q", Sql.like(q.trim()));
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND a.status = :status");
            p.put("status", status);
        }
        if (currency != null && !currency.isBlank()) {
            sql.append(" AND a.currency = :ccy");
            p.put("ccy", currency);
        }
        if (type != null && !type.isBlank()) {
            sql.append(" AND a.type = :type");
            p.put("type", type);
        }
        sql.append(" ORDER BY a.type DESC, a.code");
        return jdbc.sql(sql.toString()).params(p).query(AccountRepository::map).list();
    }

    public String nextCustomerCode() {
        long n = jdbc.sql("SELECT nextval('account_code_seq')").query(Long.class).single();
        return String.format("2100-%04d", n);
    }

    public void insert(UUID id, UUID workspaceId, String code, String name, String type, String normalSide, String currency,
                       boolean systemAccount, UUID createdBy, Instant at) {
        jdbc.sql("""
                        INSERT INTO accounts (id, workspace_id, code, name, type, normal_side, currency, status, allow_negative,
                                              system_account, created_by, created_at)
                        VALUES (:id, :ws, :code, :name, :type, :side, :ccy, 'ACTIVE', false, :sys, :by, :at)
                        """)
                .param("id", id).param("ws", workspaceId).param("code", code).param("name", name).param("type", type)
                .param("side", normalSide).param("ccy", currency).param("sys", systemAccount).param("by", createdBy)
                .param("at", Sql.ts(at))
                .update();
        jdbc.sql("""
                        INSERT INTO account_balances (account_id, workspace_id, currency, allow_negative, updated_at)
                        VALUES (:id, :ws, :ccy, false, :at)
                        """)
                .param("id", id).param("ws", workspaceId).param("ccy", currency).param("at", Sql.ts(at))
                .update();
    }

    /** Creates the workspace's funding clearing account for a currency if it does not exist yet. */
    public AccountRow ensureFunding(UUID workspaceId, String currency, String currencyName, Instant at) {
        Optional<AccountRow> existing = findFunding(workspaceId, currency);
        if (existing.isPresent()) {
            return existing.get();
        }
        UUID id = Ids.newId(at);
        int inserted = jdbc.sql("""
                        INSERT INTO accounts (id, workspace_id, code, name, type, normal_side, currency, status, allow_negative,
                                              system_account, created_at)
                        VALUES (:id, :ws, :code, :name, 'FUNDING', 'DEBIT', :ccy, 'ACTIVE', false, true, :at)
                        ON CONFLICT (workspace_id, currency) WHERE type = 'FUNDING' DO NOTHING
                        """)
                .param("id", id).param("ws", workspaceId).param("code", "1010-" + currency)
                .param("name", "Simulated funding clearing (" + currencyName + ")").param("ccy", currency)
                .param("at", Sql.ts(at))
                .update();
        if (inserted == 1) {
            jdbc.sql("""
                            INSERT INTO account_balances (account_id, workspace_id, currency, allow_negative, updated_at)
                            VALUES (:id, :ws, :ccy, false, :at)
                            """)
                    .param("id", id).param("ws", workspaceId).param("ccy", currency).param("at", Sql.ts(at))
                    .update();
        }
        return findFunding(workspaceId, currency).orElseThrow();
    }

    public void updateStatus(UUID id, String status, String reason, Instant at) {
        jdbc.sql("UPDATE accounts SET status = :status, status_reason = :reason, status_changed_at = :at WHERE id = :id")
                .param("status", status).param("reason", reason).param("at", Sql.ts(at)).param("id", id)
                .update();
    }

    public long countPendingInvolving(UUID accountId) {
        return jdbc.sql("""
                        SELECT count(*) FROM transfers
                         WHERE state = 'PENDING_REVIEW' AND (source_account_id = :id OR destination_account_id = :id)
                        """)
                .param("id", accountId).query(Long.class).single();
    }

    public PageResult<EntryRow> entries(UUID workspaceId, UUID accountId, Instant from, Instant to, int page, int size) {
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        p.put("id", accountId);
        StringBuilder filter = new StringBuilder(" WHERE true");
        if (from != null) {
            filter.append(" AND posted_at >= :from");
            p.put("from", Sql.ts(from));
        }
        if (to != null) {
            filter.append(" AND posted_at < :to");
            p.put("to", Sql.ts(to));
        }
        String base = """
                WITH lines AS (
                    SELECT l.id AS line_id, j.id AS journal_id, j.reference AS journal_reference, j.kind AS journal_kind,
                           j.posted_at, j.description, t.id AS transfer_id, t.reference AS transfer_reference,
                           l.side, l.amount_minor,
                           CASE WHEN l.side = a.normal_side THEN l.amount_minor ELSE -l.amount_minor END AS signed_minor,
                           cp.code AS counterparty_code, cp.name AS counterparty_name
                      FROM journal_lines l
                      JOIN journal_transactions j ON j.id = l.journal_id
                      JOIN accounts a ON a.id = l.account_id
                      JOIN transfers t ON t.id = j.transfer_id
                      LEFT JOIN LATERAL (
                            SELECT a2.code, a2.name FROM journal_lines l2 JOIN accounts a2 ON a2.id = l2.account_id
                             WHERE l2.journal_id = l.journal_id AND l2.account_id <> l.account_id
                             ORDER BY l2.line_no LIMIT 1) cp ON true
                     WHERE l.account_id = :id AND l.workspace_id = :ws
                ), running AS (
                    SELECT *, sum(signed_minor) OVER (ORDER BY posted_at, journal_reference, line_id
                                                     ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running_minor
                      FROM lines
                )
                """;
        long total = jdbc.sql(base + "SELECT count(*) FROM running" + filter).params(p).query(Long.class).single();
        p.put("limit", size);
        p.put("offset", page * size);
        List<EntryRow> rows = jdbc.sql(base + "SELECT * FROM running" + filter
                        + " ORDER BY posted_at DESC, journal_reference DESC, line_id DESC LIMIT :limit OFFSET :offset")
                .params(p)
                .query((rs, n) -> new EntryRow(Sql.uuid(rs, "line_id"), Sql.uuid(rs, "journal_id"),
                        rs.getString("journal_reference"), rs.getString("journal_kind"), Sql.instant(rs, "posted_at"),
                        rs.getString("description"), Sql.uuid(rs, "transfer_id"), rs.getString("transfer_reference"),
                        rs.getString("side"), rs.getLong("amount_minor"), rs.getLong("running_minor"),
                        rs.getString("counterparty_code"), rs.getString("counterparty_name")))
                .list();
        return new PageResult<>(rows, page, size, total);
    }
}
