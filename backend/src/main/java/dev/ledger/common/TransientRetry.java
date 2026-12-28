package dev.ledger.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Retries a whole database transaction when PostgreSQL reports a transient concurrency error.
 *
 * <p>Retried SQLSTATEs: {@code 40001} serialization_failure, {@code 40P01} deadlock_detected and
 * {@code 55P03} lock_not_available (our {@code lock_timeout}). The supplied work must open and
 * commit its own transaction, so each retry starts from a clean snapshot. Business errors are
 * never retried. After the last attempt the caller receives a 503 with code {@code BUSY_RETRY}.
 */
@Component
public class TransientRetry {

    private static final Logger log = LoggerFactory.getLogger(TransientRetry.class);
    private static final Set<String> TRANSIENT = Set.of("40001", "40P01", "55P03");

    private final int maxRetries;
    private final AtomicLong retries = new AtomicLong();
    private final AtomicLong exhausted = new AtomicLong();

    public TransientRetry(LedgerProperties props) {
        this.maxRetries = props.posting().maxRetries();
    }

    public <T> T run(String operation, Supplier<T> work) {
        int attempt = 0;
        while (true) {
            try {
                return work.get();
            } catch (RuntimeException e) {
                String state = sqlState(e);
                if (state == null || !TRANSIENT.contains(state)) {
                    throw e;
                }
                attempt++;
                if (attempt > maxRetries) {
                    exhausted.incrementAndGet();
                    log.warn("{} gave up after {} retries, sqlstate={}", operation, maxRetries, state);
                    throw ApiException.unavailable("BUSY_RETRY",
                            "The ledger is busy with concurrent postings on these accounts. Retry with the same idempotency key.");
                }
                retries.incrementAndGet();
                long backoff = (long) (Math.pow(2, attempt - 1) * 15) + ThreadLocalRandom.current().nextLong(0, 25);
                log.info("{} transient failure sqlstate={} attempt={} backoff={}ms", operation, state, attempt, backoff);
                sleep(backoff);
            }
        }
    }

    /** Transient failures that were retried since start (for metrics and the benchmark). */
    public long retryCount() {
        return retries.get();
    }

    /** Operations that still failed after the last retry and returned BUSY_RETRY. */
    public long exhaustedCount() {
        return exhausted.get();
    }

    public static String sqlState(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 12) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
            t = t.getCause();
        }
        return null;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.unavailable("INTERRUPTED", "Request interrupted.");
        }
    }
}
