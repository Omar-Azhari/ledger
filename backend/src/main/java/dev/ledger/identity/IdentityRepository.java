package dev.ledger.identity;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class IdentityRepository {

    public record Membership(UUID workspaceId, String slug, String name, String baseCurrency, Role role) {
    }

    public record Member(UUID userId, String email, String displayName, Role role, Instant since) {
    }

    private final JdbcClient jdbc;

    public IdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<LedgerPrincipal> findUserByEmail(String email) {
        return jdbc.sql("SELECT id, email, display_name, password_hash, disabled FROM users WHERE email = :email")
                .param("email", email)
                .query((rs, n) -> new LedgerPrincipal(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getBoolean(5)))
                .optional();
    }

    public Optional<Role> findRole(UUID workspaceId, UUID userId) {
        return jdbc.sql("""
                        SELECT m.role FROM memberships m JOIN users u ON u.id = m.user_id
                         WHERE m.workspace_id = :ws AND m.user_id = :user AND NOT u.disabled
                        """)
                .param("ws", workspaceId)
                .param("user", userId)
                .query((rs, n) -> Role.valueOf(rs.getString(1)))
                .optional();
    }

    public List<Membership> memberships(UUID userId) {
        return jdbc.sql("""
                        SELECT w.id, w.slug, w.name, w.base_currency, m.role
                          FROM memberships m JOIN workspaces w ON w.id = m.workspace_id
                         WHERE m.user_id = :user
                         ORDER BY w.name
                        """)
                .param("user", userId)
                .query((rs, n) -> new Membership(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4).trim(), Role.valueOf(rs.getString(5))))
                .list();
    }

    public List<Member> members(UUID workspaceId) {
        return jdbc.sql("""
                        SELECT u.id, u.email, u.display_name, m.role, m.created_at
                          FROM memberships m JOIN users u ON u.id = m.user_id
                         WHERE m.workspace_id = :ws
                         ORDER BY m.role DESC, u.display_name
                        """)
                .param("ws", workspaceId)
                .query((rs, n) -> new Member(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        Role.valueOf(rs.getString(4)), rs.getTimestamp(5).toInstant()))
                .list();
    }

    public void insertUser(UUID id, String email, String displayName, String passwordHash, Instant at) {
        jdbc.sql("INSERT INTO users (id, email, display_name, password_hash, created_at) VALUES (:id, :email, :name, :hash, :at)")
                .param("id", id).param("email", email).param("name", displayName).param("hash", passwordHash)
                .param("at", java.sql.Timestamp.from(at))
                .update();
    }

    public void insertWorkspace(UUID id, String slug, String name, String baseCurrency, Instant at) {
        jdbc.sql("INSERT INTO workspaces (id, slug, name, base_currency, created_at) VALUES (:id, :slug, :name, :ccy, :at)")
                .param("id", id).param("slug", slug).param("name", name).param("ccy", baseCurrency)
                .param("at", java.sql.Timestamp.from(at))
                .update();
    }

    public void insertMembership(UUID workspaceId, UUID userId, Role role, Instant at) {
        jdbc.sql("INSERT INTO memberships (workspace_id, user_id, role, created_at) VALUES (:ws, :user, :role, :at)")
                .param("ws", workspaceId).param("user", userId).param("role", role.name())
                .param("at", java.sql.Timestamp.from(at))
                .update();
    }

    public long countWorkspaces() {
        return jdbc.sql("SELECT count(*) FROM workspaces").query(Long.class).single();
    }

    public Optional<String> workspaceName(UUID workspaceId) {
        return jdbc.sql("SELECT name FROM workspaces WHERE id = :id").param("id", workspaceId).query(String.class).optional();
    }

    public record DirectoryEntry(String email, String displayName, String roles) {
    }

    /** Sandbox sign-in directory for demo mode: each user with their role per workspace. */
    public List<DirectoryEntry> demoDirectory() {
        return jdbc.sql("""
                        SELECT u.email, u.display_name,
                               string_agg(w.name || ': ' || m.role, ' · ' ORDER BY w.name) AS roles
                          FROM users u
                          JOIN memberships m ON m.user_id = u.id
                          JOIN workspaces w ON w.id = m.workspace_id
                         GROUP BY u.id, u.email, u.display_name
                         ORDER BY min(CASE m.role WHEN 'ADMIN' THEN 0 WHEN 'REVIEWER' THEN 1 WHEN 'OPERATOR' THEN 2 ELSE 3 END),
                                  u.email
                        """)
                .query((rs, n) -> new DirectoryEntry(rs.getString(1), rs.getString(2), rs.getString(3)))
                .list();
    }}
