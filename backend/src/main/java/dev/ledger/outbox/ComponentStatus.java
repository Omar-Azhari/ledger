package dev.ledger.outbox;

import dev.ledger.audit.Redactor;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Liveness of background components, stored in the database so the API process (which may be
 * a different container) can show relay and consumer health on the Events screen.
 */
@Component
public class ComponentStatus {

    public record StatusView(String component, String instance, boolean healthy, String detail, Instant updatedAt) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final String instance = ManagementFactory.getRuntimeMXBean().getName();

    public ComponentStatus(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public void report(String component, boolean healthy, String detail) {
        jdbc.sql("""
                        INSERT INTO component_status (component, instance, healthy, detail, updated_at)
                        VALUES (:c, :i, :h, :d, :at)
                        ON CONFLICT (component) DO UPDATE SET instance = EXCLUDED.instance, healthy = EXCLUDED.healthy,
                                                               detail = EXCLUDED.detail, updated_at = EXCLUDED.updated_at
                        """)
                .param("c", component).param("i", instance).param("h", healthy)
                .param("d", detail == null ? null : Redactor.text(detail).substring(0, Math.min(Redactor.text(detail).length(), 480)))
                .param("at", Sql.ts(clock.instant()))
                .update();
    }

    public List<StatusView> all() {
        return jdbc.sql("SELECT * FROM component_status ORDER BY component")
                .query((rs, n) -> new StatusView(rs.getString("component"), rs.getString("instance"), rs.getBoolean("healthy"),
                        rs.getString("detail"), Sql.instant(rs, "updated_at")))
                .list();
    }
}
