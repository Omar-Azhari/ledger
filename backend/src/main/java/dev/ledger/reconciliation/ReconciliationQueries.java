package dev.ledger.reconciliation;

import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class ReconciliationQueries {

    public record CurrencyTotals(String currency, String statementMinor, String matchedMinor, String exceptionMinor,
                                 String dismissedMinor, String ledgerUnmatchedMinor) {
    }

    public record ImportView(UUID id, String format, String sourceLabel, String fileName, String sha256, int rowCount,
                             int errorCount, LocalDate periodStart, LocalDate periodEnd, String importedByName,
                             Instant createdAt, int matched, int exceptions, int dismissed) {
    }

    public record LineView(UUID id, int lineNo, LocalDate valueDate, String reference, String description, String currency,
                           String amountMinor, String status, String exceptionCode, String exceptionDetail,
                           JsonNode candidates, UUID matchedTransferId, String matchedTransferReference, String matchMethod,
                           String resolvedByName, Instant resolvedAt, String resolutionNote) {
    }

    public record RowErrorView(int lineNo, String field, String message) {
    }

    public record LedgerItem(UUID transferId, String reference, String currency, String amountMinor, Instant postedAt,
                             String sourceCode, String destinationCode) {
    }

    public record ImportDetail(ImportView summary, List<LineView> lines, List<RowErrorView> rowErrors,
                               List<LedgerItem> unmatchedLedger, List<CurrencyTotals> totals) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public ReconciliationQueries(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private static final String IMPORT_SELECT = """
            SELECT si.*, u.display_name,
                   (SELECT count(*) FROM statement_lines sl WHERE sl.import_id = si.id AND sl.status = 'MATCHED') AS matched,
                   (SELECT count(*) FROM statement_lines sl WHERE sl.import_id = si.id AND sl.status = 'EXCEPTION') AS exceptions,
                   (SELECT count(*) FROM statement_lines sl WHERE sl.import_id = si.id AND sl.status = 'DISMISSED') AS dismissed
              FROM statement_imports si JOIN users u ON u.id = si.imported_by
            """;

    private ImportView mapImport(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new ImportView(Sql.uuid(rs, "id"), rs.getString("format"), rs.getString("source_label"), rs.getString("file_name"),
                rs.getString("file_sha256"), rs.getInt("row_count"), rs.getInt("error_count"), Sql.date(rs, "period_start"),
                Sql.date(rs, "period_end"), rs.getString("display_name"), Sql.instant(rs, "created_at"), rs.getInt("matched"),
                rs.getInt("exceptions"), rs.getInt("dismissed"));
    }

    public PageResult<ImportView> imports(UUID ws, int page, int size) {
        long total = jdbc.sql("SELECT count(*) FROM statement_imports WHERE workspace_id = :ws").param("ws", ws)
                .query(Long.class).single();
        List<ImportView> items = jdbc.sql(IMPORT_SELECT + " WHERE si.workspace_id = :ws ORDER BY si.created_at DESC LIMIT :limit OFFSET :offset")
                .param("ws", ws).param("limit", size).param("offset", page * size)
                .query(this::mapImport).list();
        return new PageResult<>(items, page, size, total);
    }

    public Optional<ImportDetail> detail(UUID ws, UUID importId, int windowDays) {
        Optional<ImportView> summary = jdbc.sql(IMPORT_SELECT + " WHERE si.workspace_id = :ws AND si.id = :id")
                .param("ws", ws).param("id", importId).query(this::mapImport).optional();
        if (summary.isEmpty()) {
            return Optional.empty();
        }
        List<LineView> lines = jdbc.sql("""
                        SELECT sl.*, m.transfer_id, t.reference AS t_reference, m.method, u.display_name
                          FROM statement_lines sl
                          LEFT JOIN reconciliation_matches m ON m.statement_line_id = sl.id
                          LEFT JOIN transfers t ON t.id = m.transfer_id
                          LEFT JOIN users u ON u.id = sl.resolved_by
                         WHERE sl.workspace_id = :ws AND sl.import_id = :id
                         ORDER BY sl.line_no
                        """)
                .param("ws", ws).param("id", importId)
                .query((rs, n) -> {
                    String candidates = rs.getString("candidates");
                    return new LineView(Sql.uuid(rs, "id"), rs.getInt("line_no"), Sql.date(rs, "value_date"), rs.getString("reference"),
                            rs.getString("description"), Sql.ccy(rs, "currency"), Long.toString(rs.getLong("amount_minor")),
                            rs.getString("status"), rs.getString("exception_code"), rs.getString("exception_detail"),
                            candidates == null ? null : json.readTree(candidates), Sql.uuid(rs, "transfer_id"),
                            rs.getString("t_reference"), rs.getString("method"), rs.getString("display_name"),
                            Sql.instant(rs, "resolved_at"), rs.getString("resolution_note"));
                })
                .list();
        List<RowErrorView> errors = jdbc.sql("SELECT line_no, field, message FROM statement_row_errors WHERE import_id = :id ORDER BY line_no, id")
                .param("id", importId)
                .query((rs, n) -> new RowErrorView(rs.getInt("line_no"), rs.getString("field"), rs.getString("message")))
                .list();
        List<LedgerItem> unmatched = new ArrayList<>();
        ImportView s = summary.get();
        if (s.periodStart() != null) {
            unmatched = jdbc.sql("""
                            SELECT t.id, t.reference, t.currency, t.amount_minor, t.posted_at, sa.code AS s_code, da.code AS d_code
                              FROM transfers t
                              JOIN accounts sa ON sa.id = t.source_account_id
                              JOIN accounts da ON da.id = t.destination_account_id
                             WHERE t.workspace_id = :ws AND t.posted_at IS NOT NULL
                               AND (t.posted_at AT TIME ZONE 'UTC')::date BETWEEN :from AND :to
                               AND NOT EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.transfer_id = t.id)
                             ORDER BY t.posted_at LIMIT 200
                            """)
                    .param("ws", ws).param("from", s.periodStart()).param("to", s.periodEnd())
                    .query((rs, n) -> new LedgerItem(Sql.uuid(rs, "id"), rs.getString("reference"), Sql.ccy(rs, "currency"),
                            Long.toString(rs.getLong("amount_minor")), Sql.instant(rs, "posted_at"), rs.getString("s_code"),
                            rs.getString("d_code")))
                    .list();
        }
        List<CurrencyTotals> totals = jdbc.sql("""
                        SELECT sl.currency,
                               sum(sl.amount_minor) AS statement,
                               coalesce(sum(sl.amount_minor) FILTER (WHERE sl.status = 'MATCHED'), 0) AS matched,
                               coalesce(sum(sl.amount_minor) FILTER (WHERE sl.status = 'EXCEPTION'), 0) AS exceptions,
                               coalesce(sum(sl.amount_minor) FILTER (WHERE sl.status = 'DISMISSED'), 0) AS dismissed
                          FROM statement_lines sl WHERE sl.import_id = :id GROUP BY sl.currency ORDER BY sl.currency
                        """)
                .param("id", importId)
                .query((rs, n) -> {
                    String ccy = Sql.ccy(rs, "currency");
                    return new CurrencyTotals(ccy, rs.getBigDecimal("statement").toPlainString(),
                            rs.getBigDecimal("matched").toPlainString(), rs.getBigDecimal("exceptions").toPlainString(),
                            rs.getBigDecimal("dismissed").toPlainString(), null);
                })
                .list();
        List<LedgerItem> unmatchedFinal = unmatched;
        totals = totals.stream().map(t -> new CurrencyTotals(t.currency(), t.statementMinor(), t.matchedMinor(), t.exceptionMinor(),
                t.dismissedMinor(), Long.toString(unmatchedFinal.stream().filter(u -> u.currency().equals(t.currency()))
                .mapToLong(u -> Long.parseLong(u.amountMinor())).sum()))).toList();
        return Optional.of(new ImportDetail(s, lines, errors, unmatched, totals));
    }

    public long openExceptions(UUID ws) {
        return jdbc.sql("SELECT count(*) FROM statement_lines WHERE workspace_id = :ws AND status = 'EXCEPTION'")
                .param("ws", ws).query(Long.class).single();
    }
}
