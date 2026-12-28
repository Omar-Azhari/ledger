package dev.ledger.receipts;

import dev.ledger.common.Currencies;
import dev.ledger.common.Ids;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Money;
import dev.ledger.common.Sql;
import dev.ledger.outbox.ComponentStatus;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Simulated downstream consumer: turns posted and reversed transfers into account advices
 * ("receipts"). It demonstrates a duplicate-safe side effect under at-least-once delivery.
 *
 * <p>For each record, in one database transaction: insert {@code (consumer, event_id)} into the
 * inbox; if the row already existed, count the duplicate and stop; otherwise write the receipts.
 * The Kafka offset is committed after the transaction (ack mode RECORD), so a crash between the
 * two causes a redelivery that the inbox absorbs.
 *
 * <p>Malformed or unknown events are not retried; transient failures (for example the database
 * is briefly unavailable) are retried a bounded number of times by the container's error
 * handler, then recorded as dead letters. See {@link ConsumerErrorConfig}.
 */
@Component
@ConditionalOnProperty(name = "ledger.roles.consumer", havingValue = "true")
public class ReceiptConsumer {

    private static final Logger log = LoggerFactory.getLogger(ReceiptConsumer.class);
    public static final String LISTENER_ID = "receipt-consumer";
    private static final Set<String> KNOWN = Set.of("transfer.posted", "transfer.reversed", "transfer.held",
            "transfer.rejected", "transfer.failed");

    /** Thrown for events that can never succeed; the error handler skips retries for it. */
    public static class PoisonEventException extends RuntimeException {
        public PoisonEventException(String message) {
            super(message);
        }
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final Currencies currencies;
    private final ComponentStatus status;
    private final Clock clock;
    private final String consumerName;
    private final AtomicLong processed = new AtomicLong();
    private final AtomicLong duplicates = new AtomicLong();
    private volatile Instant lastReport = Instant.EPOCH;

    public ReceiptConsumer(JdbcClient jdbc, TransactionTemplate tx, JsonMapper json, Currencies currencies,
                           ComponentStatus status, Clock clock, LedgerProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.currencies = currencies;
        this.status = status;
        this.clock = clock;
        this.consumerName = props.consumer().name();
    }

    @KafkaListener(id = LISTENER_ID, topics = "${ledger.outbox.topic}", groupId = "ledger-receipts")
    public void onMessage(ConsumerRecord<String, String> record) {
        JsonNode envelope = parse(record.value());
        UUID eventId = uuid(envelope, "eventId");
        UUID workspaceId = uuid(envelope, "workspaceId");
        String type = text(envelope, "eventType");
        if (!KNOWN.contains(type)) {
            throw new PoisonEventException("Unknown event type '" + type + "'.");
        }
        if (envelope.path("eventVersion").asInt(-1) != 1) {
            throw new PoisonEventException("Unsupported event version " + envelope.path("eventVersion") + ".");
        }
        JsonNode data = envelope.path("data");
        boolean firstTime = Boolean.TRUE.equals(tx.execute(s -> handle(eventId, workspaceId, type, data)));
        if (firstTime) {
            processed.incrementAndGet();
        } else {
            duplicates.incrementAndGet();
            log.info("Duplicate delivery of event {} ({}) ignored", eventId, type);
        }
        report();
    }

    private boolean handle(UUID eventId, UUID workspaceId, String type, JsonNode data) {
        Instant now = clock.instant();
        Boolean inserted = jdbc.sql("""
                        INSERT INTO consumer_inbox (consumer, event_id, workspace_id, event_type, first_processed_at, last_seen_at)
                        VALUES (:c, :e, :ws, :type, :at, :at)
                        ON CONFLICT (consumer, event_id) DO UPDATE
                           SET duplicate_count = consumer_inbox.duplicate_count + 1, last_seen_at = EXCLUDED.last_seen_at
                        RETURNING (xmax = 0) AS inserted
                        """)
                .param("c", consumerName).param("e", eventId).param("ws", workspaceId).param("type", type)
                .param("at", Sql.ts(now))
                .query(Boolean.class).single();
        if (!Boolean.TRUE.equals(inserted)) {
            return false;
        }
        if (!"transfer.posted".equals(type) && !"transfer.reversed".equals(type)) {
            return true;
        }
        UUID transferId = uuid(data, "transferId");
        String currency = text(data, "currency");
        if (!currencies.exists(currency)) {
            throw new PoisonEventException("Unknown currency in event.");
        }
        long amount;
        try {
            amount = Long.parseLong(text(data, "amountMinor"));
        } catch (NumberFormatException e) {
            throw new PoisonEventException("amountMinor is not an integer.");
        }
        String reference = text(data, "reference");
        String journal = data.path("journalReference").asString("");
        boolean reversed = "transfer.reversed".equals(type);
        String formatted = Money.format(amount, currencies.scale(currency)) + " " + currency;
        if ("CUSTOMER".equals(data.path("sourceAccountType").asString(""))) {
            insertReceipt(eventId, workspaceId, transferId, uuid(data, "sourceAccountId"), reversed ? "CREDIT_ADVICE" : "DEBIT_ADVICE",
                    amount, currency, advice(data.path("sourceAccountCode").asString(""), reversed ? "credited" : "debited",
                            formatted, reference, journal, reversed), now);
        }
        if ("CUSTOMER".equals(data.path("destinationAccountType").asString(""))) {
            insertReceipt(eventId, workspaceId, transferId, uuid(data, "destinationAccountId"), reversed ? "DEBIT_ADVICE" : "CREDIT_ADVICE",
                    amount, currency, advice(data.path("destinationAccountCode").asString(""), reversed ? "debited" : "credited",
                            formatted, reference, journal, reversed), now);
        }
        return true;
    }

    private void insertReceipt(UUID eventId, UUID workspaceId, UUID transferId, UUID accountId, String kind, long amount,
                               String currency, String body, Instant at) {
        jdbc.sql("""
                        INSERT INTO receipts (id, workspace_id, event_id, transfer_id, account_id, kind, amount_minor, currency, body, created_at)
                        VALUES (:id, :ws, :e, :t, :a, :kind, :amount, :ccy, :body, :at)
                        ON CONFLICT (event_id, account_id) DO NOTHING
                        """)
                .param("id", Ids.newId(at)).param("ws", workspaceId).param("e", eventId).param("t", transferId)
                .param("a", accountId).param("kind", kind).param("amount", amount).param("ccy", currency)
                .param("body", body).param("at", Sql.ts(at))
                .update();
    }

    private static String advice(String code, String verb, String amount, String reference, String journal, boolean reversal) {
        return "Sandbox advice: " + code + " " + verb + " " + amount + (reversal ? " (reversal of " : " for ") + reference
                + (reversal ? ")" : "") + (journal.isEmpty() ? "" : ", journal " + journal)
                + ". Simulated notification; nothing was sent.";
    }

    private JsonNode parse(String value) {
        if (value == null || value.length() > 64_000) {
            throw new PoisonEventException("Missing or oversized payload.");
        }
        try {
            JsonNode node = json.readTree(value);
            if (node == null || !node.isObject()) {
                throw new PoisonEventException("Payload is not a JSON object.");
            }
            return node;
        } catch (JacksonException e) {
            throw new PoisonEventException("Payload is not valid JSON.");
        }
    }

    private static UUID uuid(JsonNode node, String field) {
        try {
            return UUID.fromString(node.path(field).asString(""));
        } catch (IllegalArgumentException e) {
            throw new PoisonEventException("Field '" + field + "' is missing or not a UUID.");
        }
    }

    private static String text(JsonNode node, String field) {
        String v = node.path(field).asString(null);
        if (v == null || v.isBlank()) {
            throw new PoisonEventException("Field '" + field + "' is missing.");
        }
        return v;
    }

    private void report() {
        Instant now = clock.instant();
        if (Duration.between(lastReport, now).toSeconds() >= 2) {
            lastReport = now;
            try {
                status.report(LISTENER_ID, true, "Processed " + processed.get() + " new event(s), ignored " + duplicates.get()
                        + " duplicate(s) since start. Last message " + now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + ".");
            } catch (RuntimeException e) {
                log.debug("status report failed: {}", e.toString());
            }
        }
    }
}
