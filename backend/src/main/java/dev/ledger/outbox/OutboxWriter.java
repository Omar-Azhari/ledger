package dev.ledger.outbox;

import dev.ledger.common.Ids;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Appends an integration event to the transactional outbox. Must be called inside the same
 * database transaction as the state change it describes: either both commit or neither does.
 *
 * <p>The stored payload is the full envelope that the relay publishes. It carries bounded
 * metadata only (ids, references, account codes, amount, currency). Free-text memos are never
 * placed in events.
 */
@Component
public class OutboxWriter {

    public static final int EVENT_VERSION = 1;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public OutboxWriter(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public UUID append(UUID workspaceId, String aggregateType, UUID aggregateId, String eventType,
                       Map<String, Object> data, Instant at) {
        UUID eventId = Ids.newId(at);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", eventId.toString());
        envelope.put("eventType", eventType);
        envelope.put("eventVersion", EVENT_VERSION);
        envelope.put("occurredAt", at.toString());
        envelope.put("workspaceId", workspaceId.toString());
        envelope.put("aggregateType", aggregateType);
        envelope.put("aggregateId", aggregateId.toString());
        envelope.put("sandbox", true);
        envelope.put("data", data);
        jdbc.sql("""
                        INSERT INTO outbox_events (id, workspace_id, aggregate_type, aggregate_id, event_type, event_version,
                                                   payload, status, next_attempt_at, created_at)
                        VALUES (:id, :ws, :atype, :aid, :type, :version, CAST(:payload AS jsonb), 'PENDING', :at, :at)
                        """)
                .param("id", eventId)
                .param("ws", workspaceId)
                .param("atype", aggregateType)
                .param("aid", aggregateId)
                .param("type", eventType)
                .param("version", EVENT_VERSION)
                .param("payload", json.writeValueAsString(envelope))
                .param("at", Sql.ts(at))
                .update();
        return eventId;
    }
}
