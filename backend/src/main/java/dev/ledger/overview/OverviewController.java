package dev.ledger.overview;

import dev.ledger.common.ApiException;
import dev.ledger.common.Currencies;
import dev.ledger.common.Sql;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import dev.ledger.ledger.IntegrityService;
import dev.ledger.outbox.EventQueries;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Overview metrics. Every number is computed from the ledger tables at request time for the
 * selected UTC date range and currency; nothing is cached or invented.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/overview")
@Tag(name = "Overview")
public class OverviewController {

    public record Health(long unbalancedJournals, long projectionDrift, long pendingReview, long reconciliationExceptions,
                         long processedEvents, long outboxPending, long outboxDead, long consumerDeadLetters,
                         boolean ledgerHealthy, Instant checkedAt) {
    }

    public record DayVolume(LocalDate day, long postedCount, String postedAmountMinor, long failedCount) {
    }

    public record Totals(long postedCount, String postedAmountMinor, long failedCount, long heldCount, long reversedCount) {
    }

    public record ExceptionItem(String kind, String severity, String title, String detail, Instant at, String targetType,
                                String targetId) {
    }

    public record Overview(LocalDate from, LocalDate to, String currency, int scale, List<String> currencies, Health health,
                           Totals totals, List<DayVolume> volume, List<ExceptionItem> exceptions, String provenance) {
    }

    private final WorkspaceAccess access;
    private final JdbcClient jdbc;
    private final IntegrityService integrity;
    private final EventQueries events;
    private final Currencies currencies;
    private final Clock clock;

    public OverviewController(WorkspaceAccess access, JdbcClient jdbc, IntegrityService integrity, EventQueries events,
                              Currencies currencies, Clock clock) {
        this.access = access;
        this.jdbc = jdbc;
        this.integrity = integrity;
        this.events = events;
        this.currencies = currencies;
        this.clock = clock;
    }

    @GetMapping
    @Operation(summary = "Ledger health strip, daily volume and open exceptions for a UTC date range and currency")
    public Overview overview(@PathVariable UUID workspaceId, @RequestParam(required = false) String from,
                             @RequestParam(required = false) String to, @RequestParam(required = false) String currency) {
        access.require(workspaceId, Role.VIEWER);
        LocalDate today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate end = parseDate(to, "to", today);
        LocalDate start = parseDate(from, "from", end.minusDays(29));
        if (start.isAfter(end)) {
            throw ApiException.field("from", "Start date must be on or before the end date.");
        }
        if (ChronoUnit.DAYS.between(start, end) > 366) {
            throw ApiException.field("from", "Choose a range of at most 366 days.");
        }
        List<String> used = jdbc.sql("SELECT DISTINCT currency FROM accounts WHERE workspace_id = :ws AND type = 'CUSTOMER' ORDER BY 1")
                .param("ws", workspaceId).query((rs, n) -> Sql.ccy(rs, "currency")).list();
        String base = jdbc.sql("SELECT base_currency FROM workspaces WHERE id = :ws").param("ws", workspaceId)
                .query((rs, n) -> Sql.ccy(rs, "base_currency")).single();
        String ccy = currency == null || currency.isBlank() ? base : currencies.require(currency, "currency").code();
        Instant fromTs = start.atStartOfDay().toInstant(ZoneOffset.UTC);
        Instant toTs = end.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);

        IntegrityService.Report report = integrity.check(workspaceId);
        EventQueries.Counts counts = events.counts(workspaceId);
        long pending = count("SELECT count(*) FROM risk_cases WHERE workspace_id = :ws AND status = 'OPEN'", workspaceId);
        long reconExceptions = count("SELECT count(*) FROM statement_lines WHERE workspace_id = :ws AND status = 'EXCEPTION'", workspaceId);
        long processed = jdbc.sql("""
                        SELECT count(*) FROM consumer_inbox WHERE workspace_id = :ws AND first_processed_at >= :from AND first_processed_at < :to
                        """)
                .param("ws", workspaceId).param("from", Sql.ts(fromTs)).param("to", Sql.ts(toTs)).query(Long.class).single();
        Health health = new Health(report.unbalancedJournals(), report.projectionDrift(), pending, reconExceptions, processed,
                counts.pending(), counts.dead(), counts.deadLetters(), report.healthy(), report.checkedAt());

        List<DayVolume> volume = jdbc.sql("""
                        SELECT d::date AS day,
                               coalesce(p.cnt, 0) AS posted_count, coalesce(p.amount, 0) AS posted_amount,
                               coalesce(f.cnt, 0) AS failed_count
                          FROM generate_series(CAST(:start AS date), CAST(:end AS date), interval '1 day') d
                          LEFT JOIN (SELECT (posted_at AT TIME ZONE 'UTC')::date AS day, count(*) AS cnt, sum(amount_minor) AS amount
                                       FROM transfers
                                      WHERE workspace_id = :ws AND kind = 'TRANSFER' AND currency = :ccy AND posted_at >= :from AND posted_at < :to
                                      GROUP BY 1) p ON p.day = d::date
                          LEFT JOIN (SELECT (created_at AT TIME ZONE 'UTC')::date AS day, count(*) AS cnt
                                       FROM transfers
                                      WHERE workspace_id = :ws AND kind = 'TRANSFER' AND currency = :ccy AND state IN ('FAILED', 'REJECTED')
                                        AND created_at >= :from AND created_at < :to
                                      GROUP BY 1) f ON f.day = d::date
                         ORDER BY 1
                        """)
                .param("start", start).param("end", end).param("ws", workspaceId).param("ccy", ccy)
                .param("from", Sql.ts(fromTs)).param("to", Sql.ts(toTs))
                .query((rs, n) -> new DayVolume(rs.getObject("day", LocalDate.class), rs.getLong("posted_count"),
                        rs.getBigDecimal("posted_amount").toPlainString(), rs.getLong("failed_count")))
                .list();

        Totals totals = jdbc.sql("""
                        SELECT count(*) FILTER (WHERE posted_at >= :from AND posted_at < :to) AS posted_count,
                               coalesce(sum(amount_minor) FILTER (WHERE posted_at >= :from AND posted_at < :to), 0) AS posted_amount,
                               count(*) FILTER (WHERE state IN ('FAILED', 'REJECTED') AND created_at >= :from AND created_at < :to) AS failed,
                               count(*) FILTER (WHERE state = 'PENDING_REVIEW') AS held,
                               count(*) FILTER (WHERE reversed_at >= :from AND reversed_at < :to) AS reversed
                          FROM transfers WHERE workspace_id = :ws AND kind = 'TRANSFER' AND currency = :ccy
                        """)
                .param("ws", workspaceId).param("ccy", ccy).param("from", Sql.ts(fromTs)).param("to", Sql.ts(toTs))
                .query((rs, n) -> new Totals(rs.getLong("posted_count"), rs.getBigDecimal("posted_amount").toPlainString(),
                        rs.getLong("failed"), rs.getLong("held"), rs.getLong("reversed")))
                .single();

        List<ExceptionItem> exceptions = new ArrayList<>();
        exceptions.addAll(jdbc.sql("""
                        SELECT rc.severity, t.reference, t.id, rc.created_at,
                               (SELECT string_agg(f->>'rule', ', ') FROM jsonb_array_elements(rc.findings) f) AS rules
                          FROM risk_cases rc JOIN transfers t ON t.id = rc.transfer_id
                         WHERE rc.workspace_id = :ws AND rc.status = 'OPEN' ORDER BY rc.created_at LIMIT 10
                        """)
                .param("ws", workspaceId)
                .query((rs, n) -> new ExceptionItem("RISK_REVIEW", rs.getString("severity"), rs.getString("reference") + " waiting for review",
                        "Triggered " + rs.getString("rules") + ". Funds are held.", Sql.instant(rs, "created_at"), "transfer",
                        Sql.uuid(rs, "id").toString()))
                .list());
        exceptions.addAll(jdbc.sql("""
                        SELECT sl.exception_code, sl.exception_detail, sl.line_no, si.file_name, si.id AS import_id, si.created_at
                          FROM statement_lines sl JOIN statement_imports si ON si.id = sl.import_id
                         WHERE sl.workspace_id = :ws AND sl.status = 'EXCEPTION' ORDER BY si.created_at DESC, sl.line_no LIMIT 10
                        """)
                .param("ws", workspaceId)
                .query((rs, n) -> new ExceptionItem("RECONCILIATION", "MEDIUM",
                        rs.getString("file_name") + " line " + rs.getInt("line_no") + ": " + rs.getString("exception_code").replace('_', ' ').toLowerCase(),
                        rs.getString("exception_detail"), Sql.instant(rs, "created_at"), "statement_import",
                        Sql.uuid(rs, "import_id").toString()))
                .list());
        exceptions.addAll(jdbc.sql("""
                        SELECT id, event_type, last_error, created_at FROM outbox_events
                         WHERE workspace_id = :ws AND status = 'DEAD' ORDER BY created_at DESC LIMIT 5
                        """)
                .param("ws", workspaceId)
                .query((rs, n) -> new ExceptionItem("EVENT_DEAD", "HIGH", rs.getString("event_type") + " delivery stopped",
                        rs.getString("last_error"), Sql.instant(rs, "created_at"), "event", Sql.uuid(rs, "id").toString()))
                .list());
        exceptions.addAll(jdbc.sql("""
                        SELECT id, error, created_at FROM consumer_dead_letters WHERE workspace_id = :ws ORDER BY id DESC LIMIT 5
                        """)
                .param("ws", workspaceId)
                .query((rs, n) -> new ExceptionItem("DEAD_LETTER", "MEDIUM", "Consumer dead letter #" + rs.getLong("id"),
                        rs.getString("error"), Sql.instant(rs, "created_at"), "dead_letter", Long.toString(rs.getLong("id"))))
                .list());
        if (!report.healthy()) {
            exceptions.add(new ExceptionItem("INTEGRITY", "HIGH", "Ledger integrity check failed",
                    report.unbalancedJournals() + " unbalanced journal(s), " + report.projectionDrift() + " projection drift(s).",
                    report.checkedAt(), "integrity", null));
        }
        exceptions.sort(Comparator.comparing((ExceptionItem e) -> severityRank(e.severity()))
                .thenComparing(ExceptionItem::at, Comparator.nullsLast(Comparator.reverseOrder())));
        if (exceptions.size() > 12) {
            exceptions = new ArrayList<>(exceptions.subList(0, 12));
        }
        return new Overview(start, end, ccy, currencies.scale(ccy), used.isEmpty() ? List.of(base) : used, health, totals, volume,
                exceptions, "Computed live from the journal, transfer, outbox and reconciliation tables. Dates are UTC.");
    }

    private long count(String sql, UUID ws) {
        return jdbc.sql(sql).param("ws", ws).query(Long.class).single();
    }

    private static int severityRank(String s) {
        return switch (s == null ? "" : s) {
            case "HIGH" -> 0;
            case "MEDIUM" -> 1;
            default -> 2;
        };
    }

    private static LocalDate parseDate(String value, String field, LocalDate fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw ApiException.field(field, "Use a date like 2026-12-01.");
        }
    }
}
