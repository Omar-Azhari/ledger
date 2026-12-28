package dev.ledger.outbox;

import dev.ledger.audit.Redactor;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Sql;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RetriableException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Publishes committed outbox rows to Kafka.
 *
 * <p>Delivery semantics are at-least-once. A row is marked PUBLISHED only after the broker
 * acknowledged it ({@code acks=all}, idempotent producer). If the relay crashes between the ack
 * and the status update, the event is published again on the next claim; consumers deduplicate
 * by event id.
 *
 * <ul>
 *   <li>Claiming: {@code FOR UPDATE SKIP LOCKED} plus a short lease, so several relay instances
 *       never publish the same row concurrently and a crashed relay's rows become claimable.</li>
 *   <li>Broker unavailable (Kafka {@link RetriableException}: timeouts, network errors, unknown
 *       topic): the row stays PENDING with capped exponential backoff, and the relay pauses the
 *       whole batch. An outage never moves events to DEAD.</li>
 *   <li>Non-retriable errors (for example record too large): bounded by
 *       {@code ledger.outbox.max-attempts}, then DEAD and visible for manual requeue.</li>
 * </ul>
 * Ordering is per partition key (transfer id) when there are no failures; after a failure,
 * a later event for the same transfer can overtake an earlier one. The consumer does not rely
 * on order.
 */
@Component
@ConditionalOnProperty(name = "ledger.roles.relay", havingValue = "true")
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    static final String COMPONENT = "outbox-relay";

    private record Claimed(UUID id, UUID workspaceId, UUID aggregateId, String eventType, String payload, int attempts,
                           Instant createdAt) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final ComponentStatus status;
    private final LedgerProperties props;
    private final Clock clock;

    private volatile Instant pausedUntil = Instant.EPOCH;
    private int consecutiveBrokerFailures;
    private Instant lastHeartbeat = Instant.EPOCH;
    private Instant lastSuccess;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka, ComponentStatus status,
                       LedgerProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kafka = kafka;
        this.status = status;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.poll-interval-ms}", initialDelay = 2000)
    public void tick() {
        try {
            publishBatch();
        } catch (RuntimeException e) {
            log.warn("Outbox relay tick failed: {}", e.toString());
            heartbeat(false, "Relay error: " + e.getMessage(), true);
        }
    }

    /** Publishes one batch. Returns the number of events acknowledged by the broker. */
    public int publishBatch() {
        Instant now = clock.instant();
        if (now.isBefore(pausedUntil)) {
            return 0;
        }
        List<Claimed> batch = claim(now);
        if (batch.isEmpty()) {
            heartbeat(true, idleDetail(), false);
            return 0;
        }
        int published = 0;
        for (int i = 0; i < batch.size(); i++) {
            Claimed e = batch.get(i);
            try {
                ProducerRecord<String, String> record = new ProducerRecord<>(props.outbox().topic(), e.aggregateId().toString(), e.payload());
                record.headers().add(new RecordHeader("ledger-event-id", e.id().toString().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ledger-event-type", e.eventType().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ledger-workspace-id", e.workspaceId().toString().getBytes(StandardCharsets.UTF_8)));
                kafka.send(record).get(props.outbox().sendTimeoutMs(), TimeUnit.MILLISECONDS);
                markPublished(e);
                published++;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                releaseLeases(batch.subList(i, batch.size()));
                return published;
            } catch (Exception ex) {
                Throwable cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
                boolean retriable = isRetriable(cause);
                markFailed(e, cause, retriable);
                if (retriable) {
                    releaseLeases(batch.subList(i + 1, batch.size()));
                    consecutiveBrokerFailures++;
                    long pauseMs = Math.min(30_000, 1000L * (1L << Math.min(5, consecutiveBrokerFailures - 1)));
                    pausedUntil = clock.instant().plusMillis(pauseMs);
                    heartbeat(false, "Broker unavailable (" + cause.getClass().getSimpleName() + "). "
                            + pendingCount() + " event(s) pending; next attempt in " + pauseMs / 1000 + "s.", true);
                    log.warn("Outbox relay paused {} ms: {}", pauseMs, cause.toString());
                    return published;
                }
            }
        }
        consecutiveBrokerFailures = 0;
        lastSuccess = clock.instant();
        heartbeat(true, "Published " + published + " event(s) at " + lastSuccess.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + ".", true);
        return published;
    }

    private List<Claimed> claim(Instant now) {
        List<Claimed> claimed = tx.execute(s -> jdbc.sql("""
                        UPDATE outbox_events o SET lease_until = :until
                         WHERE o.id IN (SELECT id FROM outbox_events
                                         WHERE status = 'PENDING' AND next_attempt_at <= :now
                                           AND (lease_until IS NULL OR lease_until < :now)
                                         ORDER BY created_at, id
                                         LIMIT :n
                                         FOR UPDATE SKIP LOCKED)
                        RETURNING o.id, o.workspace_id, o.aggregate_id, o.event_type, o.payload::text AS payload, o.attempts,
                                  o.created_at
                        """)
                .param("until", Sql.ts(now.plusSeconds(props.outbox().leaseSeconds())))
                .param("now", Sql.ts(now))
                .param("n", props.outbox().batchSize())
                .query((rs, n) -> new Claimed(Sql.uuid(rs, "id"), Sql.uuid(rs, "workspace_id"), Sql.uuid(rs, "aggregate_id"),
                        rs.getString("event_type"), rs.getString("payload"), rs.getInt("attempts"), Sql.instant(rs, "created_at")))
                .list());
        List<Claimed> sorted = new ArrayList<>(claimed == null ? List.of() : claimed);
        sorted.sort(Comparator.comparing(Claimed::createdAt).thenComparing(Claimed::id));
        return sorted;
    }

    private void markPublished(Claimed e) {
        Instant at = clock.instant();
        jdbc.sql("""
                        UPDATE outbox_events SET status = 'PUBLISHED', attempts = attempts + 1, publish_count = publish_count + 1,
                                                 published_at = :at, lease_until = NULL, last_error = NULL
                         WHERE id = :id
                        """)
                .param("at", Sql.ts(at)).param("id", e.id()).update();
    }

    private void markFailed(Claimed e, Throwable cause, boolean retriable) {
        int attempts = e.attempts() + 1;
        boolean dead = !retriable && attempts >= props.outbox().maxAttempts();
        long backoffMs = Math.min(retriable ? 30_000 : 60_000, 1000L * (1L << Math.min(6, attempts - 1)));
        backoffMs += ThreadLocalRandom.current().nextLong(0, Math.max(1, backoffMs / 5));
        String error = Redactor.text(cause.getClass().getSimpleName() + ": " + cause.getMessage());
        jdbc.sql("""
                        UPDATE outbox_events SET attempts = :attempts, status = :status, next_attempt_at = :next,
                                                 lease_until = NULL, last_error = :error
                         WHERE id = :id
                        """)
                .param("attempts", attempts).param("status", dead ? "DEAD" : "PENDING")
                .param("next", Sql.ts(clock.instant().plus(Duration.ofMillis(backoffMs))))
                .param("error", error.length() > 500 ? error.substring(0, 500) : error)
                .param("id", e.id())
                .update();
    }

    private void releaseLeases(List<Claimed> rest) {
        if (rest.isEmpty()) {
            return;
        }
        jdbc.sql("UPDATE outbox_events SET lease_until = NULL WHERE id IN (:ids)")
                .param("ids", rest.stream().map(Claimed::id).toList()).update();
    }

    static boolean isRetriable(Throwable t) {
        Throwable c = t;
        int depth = 0;
        while (c != null && depth++ < 8) {
            if (c instanceof RetriableException || c instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            c = c.getCause();
        }
        return false;
    }

    private long pendingCount() {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE status = 'PENDING'").query(Long.class).single();
    }

    private String idleDetail() {
        return consecutiveBrokerFailures > 0
                ? "Waiting for broker."
                : "Idle; no pending events." + (lastSuccess == null ? "" : " Last publish " + lastSuccess.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + ".");
    }

    private void heartbeat(boolean healthy, String detail, boolean force) {
        Instant now = clock.instant();
        if (force || Duration.between(lastHeartbeat, now).toSeconds() >= 5) {
            try {
                status.report(COMPONENT, healthy, detail);
                lastHeartbeat = now;
            } catch (RuntimeException e) {
                log.debug("heartbeat failed: {}", e.toString());
            }
        }
    }
}
