package dev.ledger.reconciliation;

import dev.ledger.common.ApiException;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Statement import, matching rules, audited resolution, and the rule that the ledger never changes. */
class ReconciliationTest extends IntegrationTest {

    @Autowired
    ReconciliationService service;

    @Autowired
    ReconciliationQueries queries;

    private record Setup(Fixtures.Ws w, UUID a, UUID b, UUID c, List<String> refs) {
    }

    private Setup setup() {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID a = fx.account(w, "Alpha", "USD", 1_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID c = fx.account(w, "Gamma", "USD", 0);
        List<UUID> ids = List.of(
                fx.transfer(w.operator(), a, b, "USD", 10_000).transferId(),
                fx.transfer(w.operator(), a, c, "USD", 20_000).transferId(),
                fx.transfer(w.operator(), a, b, "USD", 48_000).transferId(),
                fx.transfer(w.operator(), a, c, "USD", 48_000).transferId(),
                fx.transfer(w.operator(), a, b, "USD", 5_500).transferId());
        List<String> refs = ids.stream().map(id -> jdbc.sql("SELECT reference FROM transfers WHERE id = :i").param("i", id)
                .query(String.class).single()).toList();
        return new Setup(w, a, b, c, refs);
    }

    private static String today() {
        return LocalDate.now(ZoneOffset.UTC).toString();
    }

    private Map<Integer, ReconciliationQueries.LineView> lines(Fixtures.Ws w, UUID importId) {
        return queries.detail(w.id(), importId, 2).orElseThrow().lines().stream()
                .collect(Collectors.toMap(ReconciliationQueries.LineView::lineNo, l -> l));
    }

    @Test
    void matchingRulesClassifyEveryLineAndLeaveAmbiguityOpen() {
        Setup s = setup();
        String d = today();
        String csv = "value_date,reference,description,amount,currency\r\n"
                + d + "," + s.refs().get(0) + ",exact,100.00,USD\r\n"           // line 2: matched
                + d + "," + s.refs().get(1) + ",off by 15,215.00,USD\r\n"       // line 3: amount mismatch
                + d + ",,missing ref,480.00,USD\r\n"                             // line 4: two candidates
                + d + ",SBX-TRF-999999,unknown,42.00,USD\r\n"                    // line 5: unknown reference
                + d + "," + s.refs().get(0) + ",repeat,100.00,USD\r\n"          // line 6: duplicate
                + d + "," + s.refs().get(4) + ",wrong ccy,55.00,EUR\r\n"        // line 7: currency mismatch
                + "2001-01-01," + s.refs().get(4) + ",old,55.00,USD\r\n"        // line 8: date window
                + "not-a-date,X,bad,1.00,USD\r\n"                                // line 9: row error
                + d + ",Y,bad amount,-3.00,USD\r\n";                             // line 10: row error
        long journals = fx.count("SELECT count(*) FROM journal_transactions WHERE workspace_id = ?", s.w().id());
        long postedA = fx.posted(s.a());

        UUID importId = service.importStatement("ledger-clearing-v1", "../../etc/passwd.csv", "Test partner",
                csv.getBytes(StandardCharsets.UTF_8), s.w().operator());
        var detail = queries.detail(s.w().id(), importId, 2).orElseThrow();
        var l = lines(s.w(), importId);

        assertThat(detail.summary().fileName()).isEqualTo("passwd.csv");
        assertThat(l.get(2).status()).isEqualTo("MATCHED");
        assertThat(l.get(3).exceptionCode()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(l.get(4).exceptionCode()).isEqualTo("NO_REFERENCE_AMBIGUOUS");
        assertThat(l.get(4).candidates()).hasSize(2);
        assertThat(l.get(5).exceptionCode()).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(l.get(6).exceptionCode()).isEqualTo("DUPLICATE_REFERENCE");
        assertThat(l.get(7).exceptionCode()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(l.get(8).exceptionCode()).isEqualTo("DATE_OUT_OF_WINDOW");
        assertThat(detail.rowErrors()).extracting(ReconciliationQueries.RowErrorView::lineNo).containsExactlyInAnyOrder(9, 10);
        assertThat(detail.summary().matched()).isEqualTo(1);
        assertThat(detail.summary().exceptions()).isEqualTo(6);
        // The ledger is untouched by the import.
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE workspace_id = ?", s.w().id())).isEqualTo(journals);
        assertThat(fx.posted(s.a())).isEqualTo(postedA);
    }

    @Test
    void manualMatchIsAuditedAndRequiresEqualAmount() {
        Setup s = setup();
        String d = today();
        String csv = "value_date,reference,description,amount,currency\r\n"
                + d + ",,missing ref,480.00,USD\r\n"
                + d + "," + s.refs().get(1) + ",off by 15,215.00,USD\r\n";
        UUID importId = service.importStatement(null, "manual.csv", null, csv.getBytes(StandardCharsets.UTF_8), s.w().operator());
        var l = lines(s.w(), importId);
        UUID ambiguous = l.get(2).id();
        UUID mismatch = l.get(3).id();
        UUID candidate = UUID.fromString(l.get(2).candidates().get(0).get("transferId").asString());
        UUID wrongAmount = jdbc.sql("SELECT id FROM transfers WHERE reference = :r").param("r", s.refs().get(1)).query(UUID.class).single();

        assertThatThrownBy(() -> service.manualMatch(mismatch, wrongAmount, "Close enough", s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MANUAL_MATCH_AMOUNT_DIFFERS"));
        assertThatThrownBy(() -> service.manualMatch(ambiguous, candidate, "no", s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(400));
        assertThatThrownBy(() -> service.manualMatch(ambiguous, candidate, "Viewer cannot", s.w().viewer()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(403));

        service.manualMatch(ambiguous, candidate, "Matched on clearing advice text", s.w().operator());
        var after = lines(s.w(), importId);
        assertThat(after.get(2).status()).isEqualTo("MATCHED");
        assertThat(after.get(2).matchMethod()).isEqualTo("MANUAL");
        assertThat(after.get(2).resolutionNote()).isEqualTo("Matched on clearing advice text");
        assertThat(fx.count("SELECT count(*) FROM audit_events WHERE action = 'reconciliation.manual_match' AND target_id = ?",
                ambiguous.toString())).isEqualTo(1);
        assertThatThrownBy(() -> service.manualMatch(ambiguous, candidate, "Again please", s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("LINE_NOT_OPEN"));

        service.dismiss(mismatch, "Partner confirmed a fee was added on their side", s.w().operator());
        assertThat(lines(s.w(), importId).get(3).status()).isEqualTo("DISMISSED");
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE reference = ? AND state = 'POSTED'", s.refs().get(1))).isEqualTo(1);
    }

    @Test
    void fileLevelProblemsRejectTheWholeImport() {
        Setup s = setup();
        assertThatThrownBy(() -> service.importStatement(null, "bad.csv", null,
                "date,ref,amount\r\n2026-01-01,X,1.00\r\n".getBytes(StandardCharsets.UTF_8), s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("HEADER_INVALID"));
        assertThatThrownBy(() -> service.importStatement(null, "bad.csv", null, new byte[]{(byte) 0xC3, (byte) 0x28, 0x0A},
                s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ENCODING_INVALID"));
        assertThatThrownBy(() -> service.importStatement(null, "empty.csv", null, new byte[0], s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FILE_EMPTY"));

        String ok = "\uFEFFvalue_date,reference,description,amount,currency\r\n" + today() + "," + s.refs().get(0) + ",bom,100.00,USD\r\n";
        service.importStatement(null, "bom.csv", null, ok.getBytes(StandardCharsets.UTF_8), s.w().operator());
        assertThatThrownBy(() -> service.importStatement(null, "bom-again.csv", null, ok.getBytes(StandardCharsets.UTF_8), s.w().operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("IMPORT_DUPLICATE"));
    }

    @Test
    void sampleStatementProducesTheDocumentedExceptions() {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        for (int i = 0; i < 10; i++) {
            fx.transfer(w.operator(), a, b, "USD", 1_000 + i * 7);
        }
        fx.transfer(w.operator(), a, b, "USD", 48_000);
        fx.transfer(w.operator(), a, b, "USD", 48_000);
        String csv = service.sampleStatement(w.id(), 2);
        UUID importId = service.importStatement(null, "sample.csv", null, csv.getBytes(StandardCharsets.UTF_8), w.operator());
        var detail = queries.detail(w.id(), importId, 2).orElseThrow();
        var codes = detail.lines().stream().map(ReconciliationQueries.LineView::exceptionCode).filter(java.util.Objects::nonNull).toList();
        assertThat(codes).contains("AMOUNT_MISMATCH", "NO_REFERENCE_AMBIGUOUS", "UNKNOWN_REFERENCE", "DUPLICATE_REFERENCE");
        assertThat(detail.unmatchedLedger()).isNotEmpty();
        assertThat(detail.rowErrors()).isEmpty();
    }

    @Test
    void importsAreIsolatedByWorkspace() {
        Setup s = setup();
        Fixtures.Ws other = fx.workspace();
        String csv = "value_date,reference,description,amount,currency\r\n" + today() + "," + s.refs().get(0) + ",x,100.00,USD\r\n";
        UUID importId = service.importStatement(null, "iso.csv", null, csv.getBytes(StandardCharsets.UTF_8), other.operator());
        var l = lines(other, importId);
        assertThat(l.get(2).exceptionCode()).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(queries.detail(s.w().id(), importId, 2)).isEmpty();
    }
}
