package dev.ledger.transfers;

import dev.ledger.common.ApiException;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Idempotency, atomic posting and concurrency against the real database. */
class TransferPostingTest extends IntegrationTest {

    @Autowired
    TransferService transfers;

    @Test
    void sameKeySameRequestReplaysWithoutSecondPosting() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);

        var first = fx.transfer(w.operator(), a, b, "USD", 12_345, "idem-key-001");
        var second = fx.transfer(w.operator(), a, b, "USD", 12_345, "idem-key-001");

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.transferId()).isEqualTo(first.transferId());
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE workspace_id = ? AND idempotency_key = 'idem-key-001'", w.id())).isEqualTo(1);
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE transfer_id = ?", first.transferId())).isEqualTo(1);
        assertThat(fx.count("SELECT count(*) FROM transfer_attempts WHERE transfer_id = ? AND outcome = 'REPLAYED'", first.transferId())).isEqualTo(1);
        assertThat(fx.posted(a)).isEqualTo(100_000 - 12_345);
        assertThat(fx.posted(b)).isEqualTo(12_345);
    }

    @Test
    void sameKeyDifferentAmountIsAConflict() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        var first = fx.transfer(w.operator(), a, b, "USD", 1_000, "idem-key-002");

        assertThatThrownBy(() -> fx.transfer(w.operator(), a, b, "USD", 2_000, "idem-key-002"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status().value()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
                });
        assertThat(fx.posted(b)).isEqualTo(1_000);
        assertThat(fx.count("SELECT count(*) FROM transfer_attempts WHERE transfer_id = ? AND outcome = 'CONFLICT'", first.transferId())).isEqualTo(1);
    }

    @Test
    void parallelRequestsWithOneKeyPostOnce() throws Exception {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<TransferService.CreateOutcome>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return fx.transfer(w.operator(), a, b, "USD", 5_000, "idem-key-parallel");
            }));
        }
        go.countDown();
        Set<UUID> ids = ConcurrentHashMap.newKeySet();
        int created = 0;
        for (var f : results) {
            var outcome = f.get(30, TimeUnit.SECONDS);
            ids.add(outcome.transferId());
            if (!outcome.replayed()) {
                created++;
            }
        }
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(created).isEqualTo(1);
        assertThat(fx.posted(b)).isEqualTo(5_000);
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void concurrentSpendingNeverOverdraws() throws Exception {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID source = fx.account(w, "Source", "USD", 10_000);
        List<UUID> targets = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            targets.add(fx.account(w, "Target " + i, "USD", 0));
        }
        int attempts = 24;
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<UUID>> results = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            UUID dst = targets.get(i % targets.size());
            results.add(pool.submit(() -> {
                go.await();
                return fx.transfer(w.operator(), source, dst, "USD", 1_000).transferId();
            }));
        }
        go.countDown();
        int posted = 0;
        int failed = 0;
        for (var f : results) {
            String state = fx.state(f.get(30, TimeUnit.SECONDS));
            if (state.equals("POSTED")) {
                posted++;
            } else if (state.equals("FAILED")) {
                failed++;
            }
        }
        pool.shutdown();
        assertThat(posted).isEqualTo(10);
        assertThat(failed).isEqualTo(14);
        assertThat(fx.posted(source)).isZero();
        assertThat(targets.stream().mapToLong(fx::posted).sum()).isEqualTo(10_000);
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE source_account_id = ? AND failure_code = 'INSUFFICIENT_FUNDS'", source))
                .isEqualTo(14);
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void twoTransfersThatCannotBothSucceed() throws Exception {
        Fixtures.Ws w = fx.workspace();
        UUID source = fx.account(w, "Source", "USD", 10_000);
        UUID x = fx.account(w, "X", "USD", 0);
        UUID y = fx.account(w, "Y", "USD", 0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<UUID> f1 = pool.submit(() -> {
            go.await();
            return fx.transfer(w.operator(), source, x, "USD", 6_000).transferId();
        });
        Future<UUID> f2 = pool.submit(() -> {
            go.await();
            return fx.transfer(w.operator(), source, y, "USD", 6_000).transferId();
        });
        go.countDown();
        List<String> states = List.of(fx.state(f1.get(30, TimeUnit.SECONDS)), fx.state(f2.get(30, TimeUnit.SECONDS)));
        pool.shutdown();
        assertThat(states).containsExactlyInAnyOrder("POSTED", "FAILED");
        assertThat(fx.posted(source)).isEqualTo(4_000);
    }

    @Test
    void opposingTransfersDoNotDeadlock() throws Exception {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID a = fx.account(w, "A", "USD", 1_000_000);
        UUID b = fx.account(w, "B", "USD", 1_000_000);
        int rounds = 60;
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<UUID>> results = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            boolean forward = i % 2 == 0;
            results.add(pool.submit(() -> {
                go.await();
                return fx.transfer(w.operator(), forward ? a : b, forward ? b : a, "USD", 700).transferId();
            }));
        }
        go.countDown();
        for (var f : results) {
            assertThat(fx.state(f.get(60, TimeUnit.SECONDS))).isEqualTo("POSTED");
        }
        pool.shutdown();
        assertThat(fx.posted(a) + fx.posted(b)).isEqualTo(2_000_000);
        assertThat(fx.posted(a)).isEqualTo(1_000_000);
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void validationFailuresDoNotPostOrConsumeTheKey() {
        Fixtures.Ws w = fx.workspace();
        UUID usd = fx.account(w, "Dollar", "USD", 10_000);
        UUID usd2 = fx.account(w, "Dollar 2", "USD", 0);
        UUID eur = fx.account(w, "Euro", "EUR", 10_000);

        assertThatThrownBy(() -> fx.transfer(w.operator(), usd, eur, "USD", 100, "idem-key-ccy"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CURRENCY_MISMATCH"));
        assertThatThrownBy(() -> fx.transfer(w.operator(), usd, usd, "USD", 100))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SAME_ACCOUNT"));
        assertThatThrownBy(() -> fx.transfer(w.operator(), usd, UUID.randomUUID(), "USD", 100))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DESTINATION_NOT_FOUND"));
        // The key was not consumed by the rejected request.
        var ok = fx.transfer(w.operator(), usd, usd2, "USD", 100, "idem-key-ccy");
        assertThat(ok.replayed()).isFalse();
        assertThat(fx.state(ok.transferId())).isEqualTo("POSTED");
    }

    @Test
    void accountsInAnotherWorkspaceAreInvisible() {
        Fixtures.Ws mine = fx.workspace();
        Fixtures.Ws theirs = fx.workspace();
        UUID own = fx.account(mine, "Mine", "USD", 10_000);
        UUID foreign = fx.account(theirs, "Theirs", "USD", 10_000);
        assertThatThrownBy(() -> fx.transfer(mine.operator(), own, foreign, "USD", 100))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DESTINATION_NOT_FOUND"));
        assertThatThrownBy(() -> fx.transfer(mine.operator(), foreign, own, "USD", 100))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SOURCE_NOT_FOUND"));
        assertThat(fx.posted(foreign)).isEqualTo(10_000);
    }
}
