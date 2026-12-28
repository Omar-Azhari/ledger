package dev.ledger.reconciliation;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.Csv;
import dev.ledger.common.Currencies;
import dev.ledger.common.Ids;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Money;
import dev.ledger.common.Sql;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.ledger.BalanceLocks;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Imports synthetic clearing statements and matches them to posted transfers.
 *
 * <p><b>Matching rules</b> (each statement line, in file order, in one transaction):
 * <ol>
 *   <li>Line has a reference: find the transfer with that reference in the workspace.
 *       Missing: UNKNOWN_REFERENCE. Not posted: NOT_POSTED. Already matched (by an earlier
 *       line or import): DUPLICATE_REFERENCE. Currency differs: CURRENCY_MISMATCH. Amount
 *       differs: AMOUNT_MISMATCH. Posting date more than {@code date-window-days} away:
 *       DATE_OUT_OF_WINDOW. Otherwise MATCHED (AUTO).</li>
 *   <li>Line has no reference: look for unmatched posted transfers with equal amount and
 *       currency inside the date window. None, one or several candidates all stay exceptions
 *       (NO_REFERENCE_NO_CANDIDATE, NO_REFERENCE_SINGLE_CANDIDATE, NO_REFERENCE_AMBIGUOUS). A line
 *       without a reference is never matched automatically.</li>
 * </ol>
 * Reconciliation never changes the ledger. Exceptions are resolved by an audited manual match
 * (equal amount and currency required) or an audited dismissal with a reason. A workspace-level
 * advisory lock serialises imports and manual matches.
 */
@Service
public class ReconciliationService {

    public record Candidate(UUID transferId, String reference, String amountMinor, String currency, Instant postedAt,
                            String sourceCode, String destinationCode) {
    }

    private record Ledgered(UUID id, String reference, String state, String currency, long amountMinor, Instant postedAt,
                            String sourceCode, String destinationCode, boolean matched) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final BalanceLocks locks;
    private final AuditLog audit;
    private final Currencies currencies;
    private final JsonMapper json;
    private final LedgerProperties props;
    private final Clock clock;

    public ReconciliationService(JdbcClient jdbc, TransactionTemplate tx, BalanceLocks locks, AuditLog audit, Currencies currencies,
                                 JsonMapper json, LedgerProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.locks = locks;
        this.audit = audit;
        this.currencies = currencies;
        this.json = json;
        this.props = props;
        this.clock = clock;
    }

    public UUID importStatement(String formatId, String fileName, String sourceLabel, byte[] bytes, Actor actor) {
        return importStatementAt(formatId, fileName, sourceLabel, bytes, actor, clock.instant());
    }

    public UUID importStatementAt(String formatId, String fileName, String sourceLabel, byte[] bytes, Actor actor, Instant at) {
        requireOperator(actor);
        StatementFormat format = StatementFormat.byId(formatId == null || formatId.isBlank() ? StatementFormat.CLEARING_V1.id() : formatId)
                .orElseThrow(() -> ApiException.field("format", "Unknown format. Supported: "
                        + String.join(", ", StatementFormat.ALL.stream().map(StatementFormat::id).toList()) + "."));
        String text = StatementParser.decode(bytes, props.reconciliation().maxFileBytes());
        StatementParser.Result parsed = StatementParser.parse(text, format, currencies, props.reconciliation().maxRows());
        String sha = sha256(bytes);
        String safeName = StatementParser.safeFileName(fileName);
        String label = sourceLabel == null || sourceLabel.isBlank() ? "Uploaded statement" : sourceLabel.trim();
        if (label.length() > 80) {
            label = label.substring(0, 80);
        }
        String finalLabel = label;
        return tx.execute(status -> {
            locks.applyTimeouts();
            locks.advisoryLock("recon:" + actor.workspaceId());
            Optional<String> dup = jdbc.sql("SELECT file_name FROM statement_imports WHERE workspace_id = :ws AND file_sha256 = :sha")
                    .param("ws", actor.workspaceId()).param("sha", sha).query(String.class).optional();
            if (dup.isPresent()) {
                throw ApiException.conflict("IMPORT_DUPLICATE", "This exact file was already imported as " + dup.get() + ".");
            }
            UUID importId = Ids.newId(at);
            LocalDate start = parsed.lines().stream().map(StatementParser.ParsedLine::valueDate).min(LocalDate::compareTo).orElse(null);
            LocalDate end = parsed.lines().stream().map(StatementParser.ParsedLine::valueDate).max(LocalDate::compareTo).orElse(null);
            jdbc.sql("""
                            INSERT INTO statement_imports (id, workspace_id, format, source_label, file_name, file_sha256, row_count,
                                                           error_count, period_start, period_end, imported_by, created_at)
                            VALUES (:id, :ws, :format, :label, :name, :sha, :rows, :errors, :start, :end, :by, :at)
                            """)
                    .param("id", importId).param("ws", actor.workspaceId()).param("format", format.id()).param("label", finalLabel)
                    .param("name", safeName).param("sha", sha).param("rows", parsed.dataRows())
                    .param("errors", parsed.errors().size()).param("start", start).param("end", end)
                    .param("by", actor.userId()).param("at", Sql.ts(at))
                    .update();
            for (StatementParser.RowError e : parsed.errors()) {
                jdbc.sql("INSERT INTO statement_row_errors (import_id, line_no, field, message) VALUES (:i, :l, :f, :m)")
                        .param("i", importId).param("l", e.lineNo()).param("f", e.field()).param("m", e.message()).update();
            }
            int matched = 0;
            for (StatementParser.ParsedLine line : parsed.lines()) {
                if (matchLine(importId, line, actor.workspaceId(), at)) {
                    matched++;
                }
            }
            audit.recordAt(actor, "reconciliation.imported", "statement_import", importId.toString(),
                    Map.of("fileName", safeName, "format", format.id(), "rows", parsed.dataRows(), "rowErrors", parsed.errors().size(),
                            "matched", matched, "exceptions", parsed.lines().size() - matched, "sha256", sha), at);
            return importId;
        });
    }

    private boolean matchLine(UUID importId, StatementParser.ParsedLine line, UUID ws, Instant at) {
        UUID lineId = Ids.newId(at);
        int window = props.reconciliation().dateWindowDays();
        String status = "EXCEPTION";
        String code = null;
        String detail = null;
        List<Candidate> candidates = List.of();
        UUID matchTo = null;
        int scale = currencies.scale(line.currency());

        if (line.reference() != null) {
            Optional<Ledgered> found = byReference(ws, line.reference());
            if (found.isEmpty()) {
                code = "UNKNOWN_REFERENCE";
                detail = "No transfer with reference " + line.reference() + " exists in this workspace.";
            } else {
                Ledgered t = found.get();
                candidates = List.of(candidate(t));
                if (t.postedAt() == null) {
                    code = "NOT_POSTED";
                    detail = t.reference() + " is " + t.state().toLowerCase().replace('_', ' ') + " in the ledger, so nothing settled.";
                } else if (t.matched()) {
                    code = "DUPLICATE_REFERENCE";
                    detail = t.reference() + " is already matched to another statement line.";
                } else if (!t.currency().equals(line.currency())) {
                    code = "CURRENCY_MISMATCH";
                    detail = "Statement currency " + line.currency() + " differs from ledger currency " + t.currency() + ".";
                } else if (t.amountMinor() != line.amountMinor()) {
                    code = "AMOUNT_MISMATCH";
                    detail = "Statement " + Money.format(line.amountMinor(), scale) + " vs ledger " + Money.format(t.amountMinor(), scale)
                            + " " + t.currency() + " (difference " + Money.format(line.amountMinor() - t.amountMinor(), scale) + ").";
                } else if (Math.abs(ChronoUnit.DAYS.between(t.postedAt().atZone(ZoneOffset.UTC).toLocalDate(), line.valueDate())) > window) {
                    code = "DATE_OUT_OF_WINDOW";
                    detail = "Value date " + line.valueDate() + " is more than " + window + " days from the posting date "
                            + t.postedAt().atZone(ZoneOffset.UTC).toLocalDate() + ".";
                } else {
                    status = "MATCHED";
                    matchTo = t.id();
                }
            }
        } else {
            List<Ledgered> found = jdbc.sql("""
                            SELECT t.id, t.reference, t.state, t.currency, t.amount_minor, t.posted_at, sa.code AS s_code, da.code AS d_code,
                                   false AS matched
                              FROM transfers t
                              JOIN accounts sa ON sa.id = t.source_account_id
                              JOIN accounts da ON da.id = t.destination_account_id
                             WHERE t.workspace_id = :ws AND t.posted_at IS NOT NULL AND t.currency = :ccy AND t.amount_minor = :amount
                               AND (t.posted_at AT TIME ZONE 'UTC')::date BETWEEN :from AND :to
                               AND NOT EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.transfer_id = t.id)
                             ORDER BY t.posted_at LIMIT 10
                            """)
                    .param("ws", ws).param("ccy", line.currency()).param("amount", line.amountMinor())
                    .param("from", line.valueDate().minusDays(window)).param("to", line.valueDate().plusDays(window))
                    .query(this::mapLedgered).list();
            candidates = found.stream().map(ReconciliationService::candidate).toList();
            String amount = Money.format(line.amountMinor(), scale) + " " + line.currency();
            if (found.isEmpty()) {
                code = "NO_REFERENCE_NO_CANDIDATE";
                detail = "No reference, and no unmatched posted transfer of " + amount + " within " + window + " days.";
            } else if (found.size() == 1) {
                code = "NO_REFERENCE_SINGLE_CANDIDATE";
                detail = "No reference. One unmatched transfer of " + amount + " fits; confirm it manually.";
            } else {
                code = "NO_REFERENCE_AMBIGUOUS";
                detail = "No reference and " + found.size() + " unmatched transfers of " + amount + " fit. Choose one manually.";
            }
        }

        jdbc.sql("""
                        INSERT INTO statement_lines (id, import_id, workspace_id, line_no, value_date, reference, description, currency,
                                                     amount_minor, status, exception_code, exception_detail, candidates)
                        VALUES (:id, :import, :ws, :line, :date, :ref, :desc, :ccy, :amount, :status, :code, :detail,
                                CAST(:candidates AS jsonb))
                        """)
                .param("id", lineId).param("import", importId).param("ws", ws).param("line", line.lineNo())
                .param("date", line.valueDate()).param("ref", line.reference()).param("desc", line.description())
                .param("ccy", line.currency()).param("amount", line.amountMinor()).param("status", status)
                .param("code", code).param("detail", detail)
                .param("candidates", candidates.isEmpty() ? null : json.writeValueAsString(candidates))
                .update();
        if (matchTo != null) {
            jdbc.sql("""
                            INSERT INTO reconciliation_matches (id, workspace_id, statement_line_id, transfer_id, method, created_at)
                            VALUES (:id, :ws, :line, :transfer, 'AUTO', :at)
                            """)
                    .param("id", Ids.newId(at)).param("ws", ws).param("line", lineId).param("transfer", matchTo)
                    .param("at", Sql.ts(at)).update();
            return true;
        }
        return false;
    }

    public void manualMatch(UUID lineId, UUID transferId, String reason, Actor actor) {
        manualMatchAt(lineId, transferId, reason, actor, clock.instant());
    }

    public void manualMatchAt(UUID lineId, UUID transferId, String reason, Actor actor, Instant at) {
        requireOperator(actor);
        String why = requireReason(reason);
        tx.execute(status -> {
            locks.applyTimeouts();
            locks.advisoryLock("recon:" + actor.workspaceId());
            var line = lockLine(actor.workspaceId(), lineId);
            Ledgered t = jdbc.sql(ledgeredSql() + " WHERE t.workspace_id = :ws AND t.id = :id")
                    .param("ws", actor.workspaceId()).param("id", transferId).query(this::mapLedgered).optional()
                    .orElseThrow(() -> ApiException.notFound("TRANSFER_NOT_FOUND", "Transfer not found."));
            if (t.postedAt() == null) {
                throw ApiException.unprocessable("NOT_POSTED", t.reference() + " was never posted, so it cannot settle.");
            }
            if (t.matched()) {
                throw ApiException.conflict("ALREADY_MATCHED", t.reference() + " is already matched to another statement line.");
            }
            if (!t.currency().equals(line.currency()) || t.amountMinor() != line.amountMinor()) {
                throw ApiException.unprocessable("MANUAL_MATCH_AMOUNT_DIFFERS",
                        "A manual match needs the same amount and currency. Dismiss the line with a reason instead; the ledger is never adjusted to fit a statement.");
            }
            jdbc.sql("""
                            INSERT INTO reconciliation_matches (id, workspace_id, statement_line_id, transfer_id, method, matched_by, reason, created_at)
                            VALUES (:id, :ws, :line, :transfer, 'MANUAL', :by, :reason, :at)
                            """)
                    .param("id", Ids.newId(at)).param("ws", actor.workspaceId()).param("line", lineId).param("transfer", transferId)
                    .param("by", actor.userId()).param("reason", why).param("at", Sql.ts(at)).update();
            jdbc.sql("""
                            UPDATE statement_lines SET status = 'MATCHED', resolved_by = :by, resolved_at = :at, resolution_note = :note
                             WHERE id = :id
                            """)
                    .param("by", actor.userId()).param("at", Sql.ts(at)).param("note", why).param("id", lineId).update();
            audit.recordAt(actor, "reconciliation.manual_match", "statement_line", lineId.toString(),
                    Map.of("transfer", t.reference(), "previousException", line.exceptionCode(), "reason", why), at);
            return null;
        });
    }

    public void dismiss(UUID lineId, String reason, Actor actor) {
        dismissAt(lineId, reason, actor, clock.instant());
    }

    public void dismissAt(UUID lineId, String reason, Actor actor, Instant at) {
        requireOperator(actor);
        String why = requireReason(reason);
        tx.execute(status -> {
            locks.applyTimeouts();
            locks.advisoryLock("recon:" + actor.workspaceId());
            var line = lockLine(actor.workspaceId(), lineId);
            jdbc.sql("""
                            UPDATE statement_lines SET status = 'DISMISSED', resolved_by = :by, resolved_at = :at, resolution_note = :note
                             WHERE id = :id
                            """)
                    .param("by", actor.userId()).param("at", Sql.ts(at)).param("note", why).param("id", lineId).update();
            audit.recordAt(actor, "reconciliation.dismissed", "statement_line", lineId.toString(),
                    Map.of("exception", line.exceptionCode(), "reason", why), at);
            return null;
        });
    }

    private record LockedLine(UUID id, String status, String exceptionCode, String currency, long amountMinor) {
    }

    private LockedLine lockLine(UUID ws, UUID lineId) {
        LockedLine line = jdbc.sql("""
                        SELECT id, status, exception_code, currency, amount_minor FROM statement_lines
                         WHERE workspace_id = :ws AND id = :id FOR UPDATE
                        """)
                .param("ws", ws).param("id", lineId)
                .query((rs, n) -> new LockedLine(Sql.uuid(rs, "id"), rs.getString("status"), rs.getString("exception_code"),
                        Sql.ccy(rs, "currency"), rs.getLong("amount_minor")))
                .optional()
                .orElseThrow(() -> ApiException.notFound("LINE_NOT_FOUND", "Statement line not found."));
        if (!"EXCEPTION".equals(line.status())) {
            throw ApiException.conflict("LINE_NOT_OPEN", "This line is already " + line.status().toLowerCase() + ".");
        }
        return line;
    }

    /**
     * Builds a fictional clearing statement from the workspace's unmatched posted transfers, with
     * deliberate exceptions: one amount mismatch, one line without reference (ambiguous when two
     * transfers share amount and date), one duplicate line, one unknown reference, and one
     * omitted transfer that shows up as an unmatched ledger item.
     */
    public String sampleStatement(UUID ws, int days) {
        Instant now = clock.instant();
        return sampleStatement(ws, now.minus(days, ChronoUnit.DAYS), now);
    }

    public String sampleStatement(UUID ws, Instant from, Instant to) {
        List<Ledgered> all = jdbc.sql(ledgeredSql() + """
                         WHERE t.workspace_id = :ws AND t.posted_at IS NOT NULL AND t.posted_at >= :from AND t.posted_at < :to
                           AND NOT EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.transfer_id = t.id)
                         ORDER BY t.posted_at, t.reference LIMIT 5000
                        """)
                .param("ws", ws).param("from", Sql.ts(from)).param("to", Sql.ts(to)).query(this::mapLedgered).list();
        if (all.size() < 6) {
            throw ApiException.conflict("NOTHING_TO_RECONCILE",
                    "Fewer than six unmatched posted transfers in this period. Post more transfers first.");
        }
        // The unreferenced line comes from the most recent pair of transfers with the same amount and
        // currency posted within a day of each other, so it has two plausible matches.
        Ledgered ambiguousWith = null;
        Ledgered ambiguousPartner = null;
        outer:
        for (int i = all.size() - 1; i > 0; i--) {
            Ledgered b = all.get(i);
            for (int j = i - 1; j >= 0; j--) {
                Ledgered a = all.get(j);
                if (ChronoUnit.HOURS.between(a.postedAt(), b.postedAt()) > 24) {
                    break;
                }
                if (a.currency().equals(b.currency()) && a.amountMinor() == b.amountMinor()) {
                    ambiguousWith = a;
                    ambiguousPartner = b;
                    break outer;
                }
            }
        }
        // The statement covers the 40 most recent unmatched postings (plus that pair), oldest first
        // like a bank file, so each new posting makes a new statement.
        List<Ledgered> items = new java.util.ArrayList<>(all.subList(Math.max(0, all.size() - 40), all.size()));
        for (Ledgered extra : java.util.Arrays.asList(ambiguousWith, ambiguousPartner)) {
            if (extra != null && !items.contains(extra)) {
                items.add(extra);
            }
        }
        items.sort(java.util.Comparator.comparing(Ledgered::postedAt).thenComparing(Ledgered::reference));
        int ambiguousIndex = ambiguousWith == null ? -1 : items.indexOf(ambiguousWith);
        List<Integer> pool = java.util.stream.IntStream.range(1, items.size()).filter(k -> k != ambiguousIndex).boxed().toList();
        int mismatchIndex = pool.get(0);
        int omitIndex = pool.get(1);
        int duplicateIndex = pool.get(2);
        StringBuilder sb = new StringBuilder();
        sb.append(Csv.row("value_date", "reference", "description", "amount", "currency"));
        for (int i = 0; i < items.size(); i++) {
            Ledgered t = items.get(i);
            int scale = currencies.scale(t.currency());
            String date = t.postedAt().atZone(ZoneOffset.UTC).toLocalDate().toString();
            if (i == ambiguousIndex) {
                sb.append(Csv.row(date, "", "Clearing credit, reference missing", Money.plain(t.amountMinor(), scale), t.currency()));
                continue;
            }
            if (i == omitIndex) {
                continue;
            }
            long amount = i == mismatchIndex ? t.amountMinor() + (long) Math.pow(10, scale) * 15 : t.amountMinor();
            sb.append(Csv.row(date, t.reference(), "Clearing " + t.sourceCode() + " to " + t.destinationCode(),
                    Money.plain(amount, scale), t.currency()));
            if (i == duplicateIndex) {
                sb.append(Csv.row(date, t.reference(), "Clearing " + t.sourceCode() + " to " + t.destinationCode() + " (repeat)",
                        Money.plain(amount, scale), t.currency()));
            }
        }
        Ledgered last = items.get(items.size() - 1);
        sb.append(Csv.row(last.postedAt().atZone(ZoneOffset.UTC).toLocalDate().toString(), "SBX-TRF-999999",
                "Clearing fee adjustment (not in ledger)", Money.plain(4200, 2), "USD"));
        return sb.toString();
    }

    private String ledgeredSql() {
        return """
                SELECT t.id, t.reference, t.state, t.currency, t.amount_minor, t.posted_at, sa.code AS s_code, da.code AS d_code,
                       EXISTS (SELECT 1 FROM reconciliation_matches m WHERE m.transfer_id = t.id) AS matched
                  FROM transfers t
                  JOIN accounts sa ON sa.id = t.source_account_id
                  JOIN accounts da ON da.id = t.destination_account_id
                """;
    }

    private Optional<Ledgered> byReference(UUID ws, String reference) {
        return jdbc.sql(ledgeredSql() + " WHERE t.workspace_id = :ws AND t.reference = :ref")
                .param("ws", ws).param("ref", reference).query(this::mapLedgered).optional();
    }

    private Ledgered mapLedgered(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Ledgered(Sql.uuid(rs, "id"), rs.getString("reference"), rs.getString("state"), Sql.ccy(rs, "currency"),
                rs.getLong("amount_minor"), Sql.instant(rs, "posted_at"), rs.getString("s_code"), rs.getString("d_code"),
                rs.getBoolean("matched"));
    }

    private static Candidate candidate(Ledgered t) {
        return new Candidate(t.id(), t.reference(), Long.toString(t.amountMinor()), t.currency(), t.postedAt(), t.sourceCode(),
                t.destinationCode());
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.trim().length() < 5 || reason.trim().length() > 300) {
            throw ApiException.field("reason", "Give a reason between 5 and 300 characters.");
        }
        return reason.trim();
    }

    private static void requireOperator(Actor actor) {
        if (!actor.role().atLeast(Role.OPERATOR)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Reconciliation changes require the operator role.");
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
