package dev.ledger.risk;

import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class RiskRuleRepository {

    public record RuleVersion(int version, RiskRules rules, String comment, UUID createdBy, String createdByName,
                              Instant createdAt) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public RiskRuleRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<RuleVersion> active(UUID workspaceId) {
        return history(workspaceId, 1).stream().findFirst();
    }

    public List<RuleVersion> history(UUID workspaceId, int limit) {
        return jdbc.sql("""
                        SELECT r.version, r.rules, r.comment, r.created_by, u.display_name, r.created_at
                          FROM risk_rule_versions r LEFT JOIN users u ON u.id = r.created_by
                         WHERE r.workspace_id = :ws ORDER BY r.version DESC LIMIT :limit
                        """)
                .param("ws", workspaceId).param("limit", limit)
                .query((rs, n) -> new RuleVersion(rs.getInt("version"),
                        json.readValue(rs.getString("rules"), RiskRules.class), rs.getString("comment"),
                        Sql.uuid(rs, "created_by"), rs.getString("display_name"), Sql.instant(rs, "created_at")))
                .list();
    }

    /** Inserts the next version. Concurrent edits race on the primary key; the loser retries. */
    public int insertNext(UUID workspaceId, RiskRules rules, String comment, UUID createdBy, Instant at) {
        int next = jdbc.sql("SELECT coalesce(max(version), 0) + 1 FROM risk_rule_versions WHERE workspace_id = :ws")
                .param("ws", workspaceId).query(Integer.class).single();
        jdbc.sql("""
                        INSERT INTO risk_rule_versions (workspace_id, version, rules, comment, created_by, created_at)
                        VALUES (:ws, :v, CAST(:rules AS jsonb), :comment, :by, :at)
                        """)
                .param("ws", workspaceId).param("v", next).param("rules", json.writeValueAsString(rules))
                .param("comment", comment).param("by", createdBy).param("at", Sql.ts(at))
                .update();
        return next;
    }
}
