package dev.ledger.ledger;

import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read model for the immutable journal. There is intentionally no update or delete API. */
@Component
public class JournalQueries {

    public record LineView(int lineNo, UUID accountId, String accountCode, String accountName, String accountType,
                           String currency, String side, String amountMinor) {
    }

    public record CurrencyTotal(String currency, String debitsMinor, String creditsMinor, boolean balanced) {
    }

    public record JournalView(UUID id, String reference, String kind, String description, Instant postedAt,
                              UUID transferId, String transferReference, String reversesReference,
                              String reversedByReference, String createdByName, List<LineView> lines,
                              List<CurrencyTotal> totals, boolean balanced) {
    }

    private final JdbcClient jdbc;

    public JournalQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public PageResult<JournalView> list(UUID workspaceId, String q, String kind, UUID accountId, Instant from, Instant to,
                                        int page, int size) {
        StringBuilder where = new StringBuilder(" WHERE j.workspace_id = :ws");
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        if (q != null && !q.isBlank()) {
            where.append(" AND (j.reference ILIKE :q OR t.reference ILIKE :q OR j.description ILIKE :q)");
            p.put("q", Sql.like(q.trim()));
        }
        if (kind != null && !kind.isBlank()) {
            where.append(" AND j.kind = :kind");
            p.put("kind", kind);
        }
        if (accountId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM journal_lines x WHERE x.journal_id = j.id AND x.account_id = :account)");
            p.put("account", accountId);
        }
        if (from != null) {
            where.append(" AND j.posted_at >= :from");
            p.put("from", Sql.ts(from));
        }
        if (to != null) {
            where.append(" AND j.posted_at < :to");
            p.put("to", Sql.ts(to));
        }
        String from_ = " FROM journal_transactions j JOIN transfers t ON t.id = j.transfer_id";
        long total = jdbc.sql("SELECT count(*)" + from_ + where).params(p).query(Long.class).single();
        p.put("limit", size);
        p.put("offset", page * size);
        List<UUID> ids = jdbc.sql("SELECT j.id" + from_ + where + " ORDER BY j.posted_at DESC, j.reference DESC LIMIT :limit OFFSET :offset")
                .params(p).query(UUID.class).list();
        return new PageResult<>(load(workspaceId, ids), page, size, total);
    }

    public List<JournalView> forTransfer(UUID workspaceId, UUID transferId) {
        List<UUID> ids = jdbc.sql("SELECT id FROM journal_transactions WHERE workspace_id = :ws AND transfer_id = :t ORDER BY posted_at")
                .param("ws", workspaceId).param("t", transferId).query(UUID.class).list();
        return load(workspaceId, ids);
    }

    private List<JournalView> load(UUID workspaceId, List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<LineView>> lines = new HashMap<>();
        jdbc.sql("""
                        SELECT l.journal_id, l.line_no, l.account_id, a.code, a.name, a.type, l.currency, l.side, l.amount_minor
                          FROM journal_lines l JOIN accounts a ON a.id = l.account_id
                         WHERE l.journal_id IN (:ids) AND l.workspace_id = :ws
                         ORDER BY l.journal_id, l.line_no
                        """)
                .param("ids", ids).param("ws", workspaceId)
                .query((rs, n) -> {
                    lines.computeIfAbsent(Sql.uuid(rs, "journal_id"), k -> new ArrayList<>()).add(new LineView(
                            rs.getInt("line_no"), Sql.uuid(rs, "account_id"), rs.getString("code"), rs.getString("name"),
                            rs.getString("type"), Sql.ccy(rs, "currency"), rs.getString("side"),
                            Long.toString(rs.getLong("amount_minor"))));
                    return null;
                }).list();
        Map<UUID, JournalView> byId = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT j.id, j.reference, j.kind, j.description, j.posted_at, j.transfer_id, t.reference AS transfer_reference,
                               o.reference AS reverses_reference, r.reference AS reversed_by_reference, u.display_name
                          FROM journal_transactions j
                          JOIN transfers t ON t.id = j.transfer_id
                          LEFT JOIN journal_transactions o ON o.id = j.reverses_journal_id
                          LEFT JOIN journal_transactions r ON r.reverses_journal_id = j.id
                          LEFT JOIN users u ON u.id = j.created_by
                         WHERE j.id IN (:ids) AND j.workspace_id = :ws
                        """)
                .param("ids", ids).param("ws", workspaceId)
                .query((rs, n) -> {
                    UUID id = Sql.uuid(rs, "id");
                    List<LineView> ls = lines.getOrDefault(id, List.of());
                    List<CurrencyTotal> totals = totals(ls);
                    byId.put(id, new JournalView(id, rs.getString("reference"), rs.getString("kind"), rs.getString("description"),
                            Sql.instant(rs, "posted_at"), Sql.uuid(rs, "transfer_id"), rs.getString("transfer_reference"),
                            rs.getString("reverses_reference"), rs.getString("reversed_by_reference"),
                            rs.getString("display_name"), ls, totals, totals.stream().allMatch(CurrencyTotal::balanced)));
                    return null;
                }).list();
        List<JournalView> ordered = new ArrayList<>();
        for (UUID id : ids) {
            JournalView v = byId.get(id);
            if (v != null) {
                ordered.add(v);
            }
        }
        return ordered;
    }

    private static List<CurrencyTotal> totals(List<LineView> lines) {
        Map<String, long[]> t = new LinkedHashMap<>();
        for (LineView l : lines) {
            long[] sums = t.computeIfAbsent(l.currency(), c -> new long[2]);
            long amount = Long.parseLong(l.amountMinor());
            if ("DEBIT".equals(l.side())) {
                sums[0] = Math.addExact(sums[0], amount);
            } else {
                sums[1] = Math.addExact(sums[1], amount);
            }
        }
        List<CurrencyTotal> out = new ArrayList<>();
        t.forEach((ccy, s) -> out.add(new CurrencyTotal(ccy, Long.toString(s[0]), Long.toString(s[1]), s[0] == s[1])));
        return out;
    }
}
