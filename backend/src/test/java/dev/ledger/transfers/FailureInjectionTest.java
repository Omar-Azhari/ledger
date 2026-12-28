package dev.ledger.transfers;

import dev.ledger.common.ApiException;
import dev.ledger.outbox.OutboxWriter;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/** Rollback after an injected failure mid-posting, and bounded retry on lock timeouts. */
@TestPropertySource(properties = {"ledger.posting.lock-timeout-ms=300", "ledger.posting.max-retries=3"})
class FailureInjectionTest extends IntegrationTest {

    @MockitoSpyBean
    OutboxWriter outbox;

    @Autowired
    TransactionTemplate tx;

    @Test
    void failureAfterJournalInsertRollsEverythingBack() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 50_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        long journalsBefore = fx.count("SELECT count(*) FROM journal_transactions WHERE workspace_id = ?", w.id());
        long outboxBefore = fx.count("SELECT count(*) FROM outbox_events WHERE workspace_id = ?", w.id());
        long auditBefore = fx.count("SELECT count(*) FROM audit_events WHERE workspace_id = ?", w.id());

        Mockito.doThrow(new IllegalStateException("injected failure after journal insert"))
                .when(outbox).append(eq(w.id()), eq("transfer"), any(), eq("transfer.posted"), any(), any());

        assertThatThrownBy(() -> fx.transfer(w.operator(), a, b, "USD", 7_000, "inject-key-0001"))
                .hasMessageContaining("injected failure");

        assertThat(fx.posted(a)).isEqualTo(50_000);
        assertThat(fx.posted(b)).isZero();
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE workspace_id = ? AND idempotency_key = 'inject-key-0001'", w.id())).isZero();
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE workspace_id = ?", w.id())).isEqualTo(journalsBefore);
        assertThat(fx.count("SELECT count(*) FROM outbox_events WHERE workspace_id = ?", w.id())).isEqualTo(outboxBefore);
        assertThat(fx.count("SELECT count(*) FROM audit_events WHERE workspace_id = ?", w.id())).isEqualTo(auditBefore);

        Mockito.reset(outbox);
        var retry = fx.transfer(w.operator(), a, b, "USD", 7_000, "inject-key-0001");
        assertThat(retry.replayed()).isFalse();
        assertThat(fx.state(retry.transferId())).isEqualTo("POSTED");
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void lockTimeoutIsRetriedThenReportedAsBusy() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 50_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            jdbc.sql("SELECT 1 FROM account_balances WHERE account_id = :a FOR UPDATE").param("a", a).query(Integer.class).single();
            locked.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        long started = System.nanoTime();
        assertThatThrownBy(() -> fx.transfer(w.operator(), a, b, "USD", 1_000, "busy-key-00001"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status().value()).isEqualTo(503);
                    assertThat(e.code()).isEqualTo("BUSY_RETRY");
                });
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(4 * 300L);
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);

        var ok = fx.transfer(w.operator(), a, b, "USD", 1_000, "busy-key-00001");
        assertThat(fx.state(ok.transferId())).isEqualTo("POSTED");
    }

    @Test
    void shortLockIsAbsorbedByRetry() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 50_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> tx.executeWithoutResult(s -> {
            jdbc.sql("SELECT 1 FROM account_balances WHERE account_id = :a FOR UPDATE").param("a", a).query(Integer.class).single();
            locked.countDown();
            try {
                Thread.sleep(450);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        var outcome = fx.transfer(w.operator(), a, b, "USD", 1_000, "retry-key-0001");
        holder.get(10, TimeUnit.SECONDS);
        assertThat(fx.state(outcome.transferId())).isEqualTo("POSTED");
        // One funding plus the transfer: the retried attempt did not create a second row.
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE workspace_id = ?", w.id())).isEqualTo(2);
    }
}
