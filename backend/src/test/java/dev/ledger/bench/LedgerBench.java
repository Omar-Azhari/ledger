package dev.ledger.bench;

import dev.ledger.common.ApiException;
import dev.ledger.common.TransientRetry;
import dev.ledger.identity.Actor;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reproducible concurrency benchmark for the posting path (TransferService.create), run against a
 * real embedded PostgreSQL 17 with the same migrations, triggers and locking as production.
 *
 * <p>It is not part of the normal test run (the class name does not end in Test). Run it with:
 * <pre>./mvnw -pl backend test -Dtest=LedgerBench -Dsurefire.failIfNoSpecifiedTests=false</pre>
 * Tune with -Dbench.threads, -Dbench.transfers, -Dbench.hotAccounts. Results are printed and
 * written to backend/target/bench/. Every run ends with the ledger integrity check; a run whose
 * money is not conserved fails.
 *
 * <p>Numbers depend on the machine. They measure the service and database only: no HTTP, no
 * JSON, no network hop, risk rules disabled, the outbox relay off (rows are still written).
 */
@TestPropertySource(properties = {
        "logging.level.dev.ledger.common.TransientRetry=WARN"
})
class LedgerBench extends IntegrationTest {

    private static final int THREADS = Integer.getInteger("bench.threads", 16);
    private static final int TRANSFERS = Integer.getInteger("bench.transfers", 2000);
    private static final int HOT = Integer.getInteger("bench.hotAccounts", 4);
    private static final long FUND = 1_000_000_000L;

    @Autowired
    TransientRetry retry;

    /** pinned: thread t only uses routes 2t and 2t+1; otherwise every transfer picks a random route. */
    record Scenario(String name, String description, List<UUID[]> routes, boolean pinned) {
    }

    record Result(String scenario, String description, int threads, int attempted, long posted, long failed,
                  long busyRetry, long transientRetries, double seconds, double perSecond,
                  double p50ms, double p95ms, double p99ms, double maxMs, boolean healthy) {
    }

    @Test
    void benchmark() throws Exception {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        Actor actor = w.operator();
        List<Result> results = new ArrayList<>();

        // Warm-up: JIT, connection pool and plan caches, not measured.
        UUID wa = fx.account(w, "warm a", "USD", FUND);
        UUID wb = fx.account(w, "warm b", "USD", FUND);
        run(new Scenario("warmup", "", List.of(new UUID[][]{{wa, wb}, {wb, wa}}), false), actor, Math.min(400, TRANSFERS / 4), 4, w);

        // 1. Disjoint pairs: each thread moves money between its own two accounts. No row contention.
        List<UUID[]> disjoint = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            UUID a = fx.account(w, "disjoint " + i + "a", "USD", FUND);
            UUID b = fx.account(w, "disjoint " + i + "b", "USD", FUND);
            disjoint.add(new UUID[]{a, b});
            disjoint.add(new UUID[]{b, a});
        }
        results.add(run(new Scenario("disjoint-pairs", THREADS + " threads, each on its own pair of accounts", disjoint, true), actor, TRANSFERS, THREADS, w));

        // 2. Hot set: every thread moves money in random directions among a few shared accounts.
        //    Without a consistent lock order this is where deadlocks appear.
        UUID[] hot = new UUID[HOT];
        for (int i = 0; i < HOT; i++) {
            hot[i] = fx.account(w, "hot " + i, "USD", FUND);
        }
        List<UUID[]> hotRoutes = new ArrayList<>();
        for (UUID a : hot) {
            for (UUID b : hot) {
                if (!a.equals(b)) {
                    hotRoutes.add(new UUID[]{a, b});
                }
            }
        }
        results.add(run(new Scenario("hot-set", THREADS + " threads, random directions among " + HOT + " shared accounts", hotRoutes, false), actor, TRANSFERS, THREADS, w));

        // 3. One hot source: payouts from a single account to many destinations.
        UUID payer = fx.account(w, "payer", "USD", FUND);
        List<UUID[]> payouts = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            payouts.add(new UUID[]{payer, fx.account(w, "payee " + i, "USD", 0)});
        }
        results.add(run(new Scenario("single-source", THREADS + " threads, one source account to 32 destinations", payouts, false), actor, TRANSFERS, THREADS, w));

        report(results);
        assertThat(results).allMatch(Result::healthy);
    }

    private Result run(Scenario s, Actor actor, int transfers, int threads, Fixtures.Ws w) throws InterruptedException {
        long retriesBefore = retry.retryCount();
        long[] latencies = new long[transfers];
        AtomicLong next = new AtomicLong();
        AtomicLong posted = new AtomicLong();
        AtomicLong failed = new AtomicLong();
        AtomicLong busy = new AtomicLong();
        ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int t = 0; t < threads; t++) {
            final int thread = t;
            pool.submit(() -> {
                try {
                    start.await();
                    while (true) {
                        int i = (int) next.getAndIncrement();
                        if (i >= transfers) {
                            break;
                        }
                        UUID[] route = s.pinned()
                                ? s.routes().get(thread * 2 + (i & 1))
                                : s.routes().get(ThreadLocalRandom.current().nextInt(s.routes().size()));
                        long amount = 1 + ThreadLocalRandom.current().nextLong(500);
                        long t0 = System.nanoTime();
                        try {
                            var outcome = fx.transfer(actor, route[0], route[1], "USD", amount, "bench-" + UUID.randomUUID());
                            if ("POSTED".equals(fx.state(outcome.transferId()))) {
                                posted.incrementAndGet();
                            } else {
                                failed.incrementAndGet();
                            }
                        } catch (ApiException e) {
                            if ("BUSY_RETRY".equals(e.code())) {
                                busy.incrementAndGet();
                            } else {
                                failed.incrementAndGet();
                                errors.add(e.code());
                            }
                        } catch (RuntimeException e) {
                            failed.incrementAndGet();
                            errors.add(e.getClass().getSimpleName());
                        } finally {
                            latencies[i] = System.nanoTime() - t0;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        long wall0 = System.nanoTime();
        start.countDown();
        done.await(10, TimeUnit.MINUTES);
        long wall = System.nanoTime() - wall0;
        pool.shutdownNow();

        boolean healthy = fx.integrity(w).healthy();
        long[] sorted = latencies.clone();
        Arrays.sort(sorted);
        double seconds = wall / 1e9;
        Result r = new Result(s.name(), s.description(), threads, transfers, posted.get(), failed.get(), busy.get(),
                retry.retryCount() - retriesBefore, round(seconds, 2), round(transfers / seconds, 1),
                ms(pct(sorted, 50)), ms(pct(sorted, 95)), ms(pct(sorted, 99)), ms(sorted[sorted.length - 1]), healthy);
        if (!errors.isEmpty()) {
            System.out.println("[bench] " + s.name() + " non-transient failures: " + errors.stream().distinct().toList());
        }
        return r;
    }

    private static long pct(long[] sorted, int p) {
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static double ms(long nanos) {
        return round(nanos / 1e6, 2);
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    private void report(List<Result> results) throws IOException {
        String pg = jdbc.sql("SHOW server_version").query(String.class).single();
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("measuredAt", Instant.now().toString());
        env.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        env.put("cpus", Runtime.getRuntime().availableProcessors());
        env.put("java", System.getProperty("java.version"));
        env.put("jvmMaxHeapMb", Runtime.getRuntime().maxMemory() / 1024 / 1024);
        env.put("postgres", pg + " (embedded, same host)");
        env.put("hikariMaxPool", 40);
        env.put("jvmUptimeMs", ManagementFactory.getRuntimeMXBean().getUptime());

        StringBuilder table = new StringBuilder();
        table.append(String.format(Locale.ROOT, "%n%-15s %7s %7s %6s %6s %8s %8s %8s %8s %8s %8s %s%n",
                "scenario", "posted", "failed", "busy", "retry", "tx/s", "p50 ms", "p95 ms", "p99 ms", "max ms", "secs", "invariants"));
        for (Result r : results) {
            table.append(String.format(Locale.ROOT, "%-15s %7d %7d %6d %6d %8.1f %8.2f %8.2f %8.2f %8.2f %8.2f %s%n",
                    r.scenario(), r.posted(), r.failed(), r.busyRetry(), r.transientRetries(), r.perSecond(), r.p50ms(),
                    r.p95ms(), r.p99ms(), r.maxMs(), r.seconds(), r.healthy() ? "hold" : "BROKEN"));
        }
        System.out.println("[bench] environment " + env);
        System.out.println(table);

        StringBuilder json = new StringBuilder("{\n  \"environment\": {");
        json.append(String.join(", ", env.entrySet().stream()
                .map(e -> "\"" + e.getKey() + "\": " + (e.getValue() instanceof Number ? e.getValue() : "\"" + e.getValue() + "\"")).toList()));
        json.append("},\n  \"results\": [\n");
        for (int i = 0; i < results.size(); i++) {
            Result r = results.get(i);
            json.append(String.format(Locale.ROOT,
                    "    {\"scenario\": \"%s\", \"description\": \"%s\", \"threads\": %d, \"attempted\": %d, \"posted\": %d, \"failed\": %d, "
                            + "\"busyRetry\": %d, \"transientRetries\": %d, \"seconds\": %.2f, \"perSecond\": %.1f, \"p50ms\": %.2f, "
                            + "\"p95ms\": %.2f, \"p99ms\": %.2f, \"maxMs\": %.2f, \"invariantsHold\": %s}%s%n",
                    r.scenario(), r.description(), r.threads(), r.attempted(), r.posted(), r.failed(), r.busyRetry(),
                    r.transientRetries(), r.seconds(), r.perSecond(), r.p50ms(), r.p95ms(), r.p99ms(), r.maxMs(), r.healthy(),
                    i < results.size() - 1 ? "," : ""));
        }
        json.append("  ]\n}\n");
        Path dir = Path.of("target", "bench");
        Files.createDirectories(dir);
        Path file = dir.resolve("ledger-bench-" + Instant.now().toString().replace(":", "").replace(".", "") + ".json");
        Files.writeString(file, json.toString(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("latest.txt"), "environment " + env + System.lineSeparator() + table, StandardCharsets.UTF_8);
        System.out.println("[bench] wrote " + file.toAbsolutePath());
    }
}
