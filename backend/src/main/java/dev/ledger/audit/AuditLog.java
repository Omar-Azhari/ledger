package dev.ledger.audit;

import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import dev.ledger.identity.Actor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Append-only audit trail. Writes join the caller's transaction, so an audited change and its
 * audit row commit or roll back together. The table rejects UPDATE, DELETE and TRUNCATE.
 */
@Component
public class AuditLog {

    public record AuditEntry(long id, UUID workspaceId, UUID actorUserId, String actorLabel, String action,
                             String targetType, String targetId, String requestId, JsonNode details, Instant createdAt) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public AuditLog(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public void record(Actor actor, String action, String targetType, String targetId, Map<String, ?> details) {
        recordAt(actor, action, targetType, targetId, details, clock.instant());
    }

    public void recordAt(Actor actor, String action, String targetType, String targetId, Map<String, ?> details, Instant at) {
        insert(actor.workspaceId(), actor.userId(), actor.label(), action, targetType, targetId, actor.requestId(), details, at);
    }

    public void recordSystem(UUID workspaceId, String action, String targetType, String targetId, Map<String, ?> details) {
        insert(workspaceId, null, "system", action, targetType, targetId, null, details, clock.instant());
    }

    private void insert(UUID workspaceId, UUID actorId, String label, String action, String targetType, String targetId,
                        String requestId, Map<String, ?> details, Instant at) {
        jdbc.sql("""
                        INSERT INTO audit_events (workspace_id, actor_user_id, actor_label, action, target_type, target_id,
                                                  request_id, details, created_at)
                        VALUES (:ws, :actor, :label, :action, :ttype, :tid, :rid, CAST(:details AS jsonb), :at)
                        """)
                .param("ws", workspaceId)
                .param("actor", actorId)
                .param("label", label)
                .param("action", action)
                .param("ttype", targetType)
                .param("tid", targetId)
                .param("rid", requestId)
                .param("details", json.writeValueAsString(Redactor.details(details)))
                .param("at", Sql.ts(at))
                .update();
    }

    public PageResult<AuditEntry> list(UUID workspaceId, String targetType, String targetId, String action, int page, int size) {
        StringBuilder where = new StringBuilder(" WHERE workspace_id = :ws");
        Map<String, Object> params = new java.util.HashMap<>();
        params.put("ws", workspaceId);
        if (targetType != null && !targetType.isBlank()) {
            where.append(" AND target_type = :ttype");
            params.put("ttype", targetType);
        }
        if (targetId != null && !targetId.isBlank()) {
            where.append(" AND target_id = :tid");
            params.put("tid", targetId);
        }
        if (action != null && !action.isBlank()) {
            where.append(" AND action LIKE :action");
            params.put("action", action.replace("%", "") + "%");
        }
        long total = jdbc.sql("SELECT count(*) FROM audit_events" + where).params(params).query(Long.class).single();
        params.put("limit", size);
        params.put("offset", page * size);
        List<AuditEntry> items = jdbc.sql("SELECT * FROM audit_events" + where + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
                .params(params)
                .query((rs, n) -> new AuditEntry(rs.getLong("id"), Sql.uuid(rs, "workspace_id"), Sql.uuid(rs, "actor_user_id"),
                        rs.getString("actor_label"), rs.getString("action"), rs.getString("target_type"),
                        rs.getString("target_id"), rs.getString("request_id"), json.readTree(rs.getString("details")),
                        Sql.instant(rs, "created_at")))
                .list();
        return new PageResult<>(new ArrayList<>(items), page, size, total);
    }

    public List<AuditEntry> forTarget(UUID workspaceId, String targetType, String targetId) {
        return list(workspaceId, targetType, targetId, null, 0, 100).items();
    }
}
