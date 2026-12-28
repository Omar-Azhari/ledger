package dev.ledger.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the {@code ledger.*} configuration tree. */
@ConfigurationProperties(prefix = "ledger")
public record LedgerProperties(
        Roles roles,
        String command,
        Demo demo,
        Security security,
        Posting posting,
        Outbox outbox,
        Consumer consumer,
        Reconciliation reconciliation) {

    public record Roles(boolean api, boolean relay, boolean consumer) {
    }

    public record Demo(boolean enabled, boolean seedOnEmpty, String password) {
    }

    public record Security(int bcryptStrength, boolean cookieSecure, int loginAttemptsPerMinute,
                           int mutationsPerMinute, int maxJsonBodyBytes) {
    }

    public record Posting(int lockTimeoutMs, int statementTimeoutMs, int maxRetries, int reversalWindowDays) {
    }

    public record Outbox(String topic, long pollIntervalMs, int batchSize, int maxAttempts, int leaseSeconds,
                         long sendTimeoutMs) {
    }

    public record Consumer(String name, int maxAttempts) {
    }

    public record Reconciliation(int maxFileBytes, int maxRows, int dateWindowDays) {
    }
}
