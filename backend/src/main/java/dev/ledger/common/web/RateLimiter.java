package dev.ledger.common.web;

import dev.ledger.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fixed-window, in-memory rate limiter. It protects a single instance from login guessing and
 * runaway clients. Limitation (documented): counters are not shared across instances.
 */
@Component
public class RateLimiter {

    private record Window(long minute, AtomicInteger count) {
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;

    public RateLimiter(Clock clock) {
        this.clock = clock;
    }

    /** Returns seconds until the window resets when over the limit, otherwise 0. */
    public long hit(String key, int limitPerMinute) {
        long nowMs = clock.millis();
        long minute = nowMs / 60_000;
        Window w = windows.compute(key, (k, old) -> old == null || old.minute() != minute
                ? new Window(minute, new AtomicInteger()) : old);
        int n = w.count().incrementAndGet();
        if (n > limitPerMinute) {
            return Math.max(1, 60 - (nowMs / 1000) % 60);
        }
        return 0;
    }

    public void enforce(String key, int limitPerMinute, String message) {
        long retryAfter = hit(key, limitPerMinute);
        if (retryAfter > 0) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", message,
                    Map.of("retryAfterSeconds", retryAfter), java.util.List.of());
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void evictOldWindows() {
        long minute = clock.millis() / 60_000;
        windows.entrySet().removeIf(e -> e.getValue().minute() < minute - 1);
    }
}
