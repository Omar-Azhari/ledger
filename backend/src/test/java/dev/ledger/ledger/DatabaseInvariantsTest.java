package dev.ledger.ledger;

import dev.ledger.common.TransientRetry;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The database itself refuses unbalanced, edited or deleted ledger history. */
class DatabaseInvariantsTest extends IntegrationTest {

    @Autowired
    TransactionTemplate tx;

    private Throwable failure(Runnable sql) {
        try {
            tx.executeWithoutResult(s -> sql.run());
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError("expected the database to reject the statement");
    }

    @Test
    void unbalancedJournalIsRejectedAtCommit() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID failed = fx.transfer(w.operator(), b, a, "USD", 5_000).transferId();
        assertThat(fx.state(failed)).isEqualTo("FAILED");
        UUID journal = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        Throwable e = failure(() -> {
            jdbc.sql("""
                            INSERT INTO journal_transactions (id, workspace_id, reference, kind, transfer_id, description, posted_at)
                            VALUES (:id, :ws, 'SBX-JRN-999001', 'TRANSFER', :t, 'forged', :at)
                            """)
                    .param("id", journal).param("ws", w.id()).param("t", failed).param("at", now).update();
            jdbc.sql("""
                            INSERT INTO journal_lines (id, journal_id, workspace_id, line_no, account_id, currency, side, amount_minor)
                            VALUES (gen_random_uuid(), :j, :ws, 1, :a, 'USD', 'DEBIT', 100),
                                   (gen_random_uuid(), :j, :ws, 2, :b, 'USD', 'CREDIT', 50)
                            """)
                    .param("j", journal).param("ws", w.id()).param("a", a).param("b", b).update();
        });
        assertThat(TransientRetry.sqlState(e)).isEqualTo("23514");
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE id = ?", journal)).isZero();
    }

    @Test
    void journalWithOneLineIsRejected() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 0);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID failed = fx.transfer(w.operator(), a, b, "USD", 5_000).transferId();
        UUID journal = UUID.randomUUID();
        Throwable e = failure(() -> {
            jdbc.sql("""
                            INSERT INTO journal_transactions (id, workspace_id, reference, kind, transfer_id, description, posted_at)
                            VALUES (:id, :ws, 'SBX-JRN-999002', 'TRANSFER', :t, 'forged', now())
                            """)
                    .param("id", journal).param("ws", w.id()).param("t", failed).update();
            jdbc.sql("""
                            INSERT INTO journal_lines (id, journal_id, workspace_id, line_no, account_id, currency, side, amount_minor)
                            VALUES (gen_random_uuid(), :j, :ws, 1, :a, 'USD', 'DEBIT', 100)
                            """)
                    .param("j", journal).param("ws", w.id()).param("a", a).update();
        });
        assertThat(TransientRetry.sqlState(e)).isEqualTo("23514");
    }

    @Test
    void postedJournalLinesCannotBeUpdatedDeletedOrTruncated() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "UPDATE journal_lines SET amount_minor = amount_minor + 1 WHERE account_id = :a").param("a", a).update())))
                .isEqualTo("P0001");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "DELETE FROM journal_lines WHERE account_id = :a").param("a", a).update())))
                .isEqualTo("P0001");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "UPDATE journal_transactions SET description = 'edited' WHERE workspace_id = :ws").param("ws", w.id()).update())))
                .isEqualTo("P0001");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql("TRUNCATE journal_lines CASCADE").update())))
                .isEqualTo("P0001");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "DELETE FROM audit_events WHERE workspace_id = :ws").param("ws", w.id()).update())))
                .isEqualTo("P0001");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "DELETE FROM transfers WHERE workspace_id = :ws").param("ws", w.id()).update())))
                .isEqualTo("P0001");
    }

    @Test
    void projectionCannotGoNegative() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        Throwable e = failure(() -> jdbc.sql("UPDATE account_balances SET posted_minor = -1 WHERE account_id = :a")
                .param("a", a).update());
        assertThat(TransientRetry.sqlState(e)).isEqualTo("23514");
        Throwable held = failure(() -> jdbc.sql("UPDATE account_balances SET held_minor = 10001 WHERE account_id = :a")
                .param("a", a).update());
        assertThat(TransientRetry.sqlState(held)).isEqualTo("23514");
    }

    @Test
    void transferTermsAndTerminalStatesAreImmutable() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 10_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 1_000).transferId();
        assertThat(fx.state(t)).isEqualTo("POSTED");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql("UPDATE transfers SET amount_minor = 999 WHERE id = :t")
                .param("t", t).update()))).isEqualTo("23514");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "UPDATE transfers SET state = 'PENDING_REVIEW', posted_at = NULL WHERE id = :t").param("t", t).update())))
                .isEqualTo("23514");
        assertThat(TransientRetry.sqlState(failure(() -> jdbc.sql(
                "UPDATE accounts SET currency = 'EUR' WHERE id = :a").param("a", a).update())))
                .isIn("23514", "23503");
    }

    @Test
    void integrityViewsAreCleanAfterNormalActivity() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 50_000);
        UUID b = fx.account(w, "Beta", "USD", 20_000);
        for (int i = 0; i < 10; i++) {
            fx.transfer(w.operator(), i % 2 == 0 ? a : b, i % 2 == 0 ? b : a, "USD", 1_000 + i);
        }
        var report = fx.integrity(w);
        assertThat(report.healthy()).isTrue();
        assertThat(report.unbalancedJournals()).isZero();
        assertThat(report.projectionDrift()).isZero();
        assertThat(report.trialBalance()).allSatisfy(c -> assertThat(c.balanced()).isTrue());
    }
}
