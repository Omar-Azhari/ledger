package dev.ledger.outbox;

import dev.ledger.audit.Redactor;
import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Read model for the Events screen: outbox rows, consumer inbox, dead letters and receipts.
 * Payloads are shown through an allow-list of envelope and data keys, so a field added to an
 * event later is hidden until someone decides it is safe to display.
 */
@Component
public class EventQueries {

    private static final Set<String> ENVELOPE_KEYS = Set.of("eventId", "eventType", "eventVersion", "occurredAt",
            "workspaceId", "aggregateType", "aggregateId", "sandbox", "data");
    private static final Set<String> DATA_KEYS = Set.of("transferId", "reference", "kind", "state", "currency", "amountMinor",
            "sourceAccountId", "destinationAccountId", "sourceAccountCode", "destinationAccountCode", "sourceAccountType",
            "destinationAccountType", "journalReference", "failureCode");

    public record ConsumerState(Instant processedAt, int duplicateCount) {
    }

    public record EventView(UUID id, String eventType, int eventVersion, String aggregateType, UUID aggregateId, String status,
                            int attempts, int publishCount, Instant nextAttemptAt, String lastError, Instant createdAt,
                            Instant publishedAt, JsonNode payload, ConsumerState consumer) {
    }

    public record InboxView(UUID eventId, String eventType, Instant firstProcessedAt, Instant lastSeenAt, int duplicateCount) {
    }

    public record DeadLetterView(long id, UUID eventId, String topic, int partition, long offset, String error,
                                 String payloadExcerpt, Instant createdAt) {
    }

    public record ReceiptView(UUID id, UUID eventId, UUID transferId, UUID accountId, String accountCode, String kind,
                              String amountMinor, String currency, String body, Instant createdAt) {
    }

    public record Counts(long pending, long published, long dead, long processed, long duplicatesSuppressed,
                         long deadLetters, long receipts) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final String consumerName;

    public EventQueries(JdbcClient jdbc, JsonMapper json, dev.ledger.common.LedgerProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.consumerName = props.consumer().name();
    }

    private EventView map(ResultSet rs, int n) throws SQLException {
        Instant processed = Sql.instant(rs, "first_processed_at");
        return new EventView(Sql.uuid(rs, "id"), rs.getString("event_type"), rs.getInt("event_version"),
                rs.getString("aggregate_type"), Sql.uuid(rs, "aggregate_id"), rs.getString("status"), rs.getInt("attempts"),
                rs.getInt("publish_count"), Sql.instant(rs, "next_attempt_at"), Redactor.text(rs.getString("last_error")),
                Sql.instant(rs, "created_at"), Sql.instant(rs, "published_at"), safePayload(rs.getString("payload")),
                processed == null ? null : new ConsumerState(processed, rs.getInt("duplicate_count")));
    }

    private static final String SELECT = """
            SELECT o.*, ci.first_processed_at, ci.duplicate_count
              FROM outbox_events o
              LEFT JOIN consumer_inbox ci ON ci.event_id = o.id AND ci.consumer = :consumer
            """;

    public PageResult<EventView> list(UUID workspaceId, String status, String type, int page, int size) {
        StringBuilder where = new StringBuilder(" WHERE o.workspace_id = :ws");
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        p.put("consumer", consumerName);
        if (status != null && !status.isBlank()) {
            where.append(" AND o.status = :status");
            p.put("status", status);
        }
        if (type != null && !type.isBlank()) {
            where.append(" AND o.event_type = :type");
            p.put("type", type);
        }
        long total = jdbc.sql("SELECT count(*) FROM outbox_events o" + where).params(p).query(Long.class).single();
        p.put("limit", size);
        p.put("offset", page * size);
        List<EventView> items = jdbc.sql(SELECT + where + " ORDER BY o.created_at DESC, o.id DESC LIMIT :limit OFFSET :offset")
                .params(p).query(this::map).list();
        return new PageResult<>(items, page, size, total);
    }

    public java.util.Optional<EventView> find(UUID workspaceId, UUID eventId) {
        return jdbc.sql(SELECT + " WHERE o.workspace_id = :ws AND o.id = :id")
                .param("ws", workspaceId).param("id", eventId).param("consumer", consumerName)
                .query(this::map).optional();
    }

    public List<EventView> forAggregate(UUID workspaceId, UUID aggregateId) {
        return jdbc.sql(SELECT + " WHERE o.workspace_id = :ws AND o.aggregate_id = :aid ORDER BY o.created_at")
                .param("ws", workspaceId).param("aid", aggregateId).param("consumer", consumerName)
                .query(this::map).list();
    }

    public Counts counts(UUID workspaceId) {
        return jdbc.sql("""
                        SELECT
                          (SELECT count(*) FROM outbox_events WHERE workspace_id = :ws AND status = 'PENDING') AS pending,
                          (SELECT count(*) FROM outbox_events WHERE workspace_id = :ws AND status = 'PUBLISHED') AS published,
                          (SELECT count(*) FROM outbox_events WHERE workspace_id = :ws AND status = 'DEAD') AS dead,
                          (SELECT count(*) FROM consumer_inbox WHERE workspace_id = :ws AND consumer = :consumer) AS processed,
                          (SELECT coalesce(sum(duplicate_count), 0) FROM consumer_inbox WHERE workspace_id = :ws AND consumer = :consumer) AS dups,
                          (SELECT count(*) FROM consumer_dead_letters WHERE workspace_id = :ws) AS dlq,
                          (SELECT count(*) FROM receipts WHERE workspace_id = :ws) AS receipts
                        """)
                .param("ws", workspaceId).param("consumer", consumerName)
                .query((rs, n) -> new Counts(rs.getLong("pending"), rs.getLong("published"), rs.getLong("dead"),
                        rs.getLong("processed"), rs.getLong("dups"), rs.getLong("dlq"), rs.getLong("receipts")))
                .single();
    }

    public List<InboxView> inbox(UUID workspaceId, int limit) {
        return jdbc.sql("""
                        SELECT event_id, event_type, first_processed_at, last_seen_at, duplicate_count FROM consumer_inbox
                         WHERE workspace_id = :ws AND consumer = :consumer
                         ORDER BY last_seen_at DESC LIMIT :limit
                        """)
                .param("ws", workspaceId).param("consumer", consumerName).param("limit", limit)
                .query((rs, n) -> new InboxView(Sql.uuid(rs, "event_id"), rs.getString("event_type"),
                        Sql.instant(rs, "first_processed_at"), Sql.instant(rs, "last_seen_at"), rs.getInt("duplicate_count")))
                .list();
    }

    public List<DeadLetterView> deadLetters(UUID workspaceId, int limit) {
        return jdbc.sql("""
                        SELECT * FROM consumer_dead_letters WHERE workspace_id = :ws
                         ORDER BY id DESC LIMIT :limit
                        """)
                .param("ws", workspaceId).param("limit", limit)
                .query((rs, n) -> new DeadLetterView(rs.getLong("id"), Sql.uuid(rs, "event_id"), rs.getString("topic"),
                        rs.getInt("kafka_partition"), rs.getLong("kafka_offset"), rs.getString("error"),
                        rs.getString("payload_excerpt"), Sql.instant(rs, "created_at")))
                .list();
    }

    public List<ReceiptView> receipts(UUID workspaceId, UUID transferId, int limit) {
        String filter = transferId == null ? "" : " AND r.transfer_id = :transfer";
        var stmt = jdbc.sql("""
                        SELECT r.*, a.code FROM receipts r JOIN accounts a ON a.id = r.account_id
                         WHERE r.workspace_id = :ws""" + filter + " ORDER BY r.created_at DESC LIMIT :limit")
                .param("ws", workspaceId).param("limit", limit);
        if (transferId != null) {
            stmt = stmt.param("transfer", transferId);
        }
        return stmt.query((rs, n) -> new ReceiptView(Sql.uuid(rs, "id"), Sql.uuid(rs, "event_id"), Sql.uuid(rs, "transfer_id"),
                        Sql.uuid(rs, "account_id"), rs.getString("code"), rs.getString("kind"),
                        Long.toString(rs.getLong("amount_minor")), Sql.ccy(rs, "currency"), rs.getString("body"),
                        Sql.instant(rs, "created_at")))
                .list();
    }

    private JsonNode safePayload(String raw) {
        JsonNode node = json.readTree(raw);
        if (!(node instanceof ObjectNode obj)) {
            return json.createObjectNode();
        }
        ObjectNode out = json.createObjectNode();
        obj.properties().forEach(e -> {
            if (ENVELOPE_KEYS.contains(e.getKey())) {
                if ("data".equals(e.getKey()) && e.getValue() instanceof ObjectNode data) {
                    ObjectNode d = json.createObjectNode();
                    data.properties().forEach(de -> {
                        if (DATA_KEYS.contains(de.getKey())) {
                            d.set(de.getKey(), de.getValue());
                        }
                    });
                    out.set("data", d);
                } else {
                    out.set(e.getKey(), e.getValue());
                }
            }
        });
        return out;
    }
}
