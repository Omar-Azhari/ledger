package dev.ledger.ledger;

import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The single place that takes account balance locks.
 *
 * <p><b>Lock order</b> (deadlock avoidance): within a transaction, locks are taken in this order
 * and never the other way round:
 * <ol>
 *   <li>the idempotency advisory lock ({@code pg_advisory_xact_lock}) for transfer creation;</li>
 *   <li>the risk case row and/or transfer row being decided or reversed;</li>
 *   <li>{@code account_balances} rows, one statement per row, in ascending UUID order
 *       (compared as lowercase hex strings, which matches PostgreSQL's uuid ordering).</li>
 * </ol>
 * Two transfers A to B and B to A therefore both lock min(A,B) first, so they queue instead of
 * deadlocking. Isolation is READ COMMITTED: after the locks are held, account state is re-read in
 * a new statement, which sees every commit that happened before the lock was granted.
 */
@Component
public class BalanceLocks {

    public static final Comparator<UUID> LOCK_ORDER = Comparator.comparing(UUID::toString);

    private final JdbcClient jdbc;
    private final LedgerProperties props;

    public BalanceLocks(JdbcClient jdbc, LedgerProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    /** Applies per-transaction lock and statement timeouts. Call first in a posting transaction. */
    public void applyTimeouts() {
        requireTransaction();
        jdbc.sql("SELECT set_config('lock_timeout', :lt, true), set_config('statement_timeout', :st, true)")
                .param("lt", props.posting().lockTimeoutMs() + "ms")
                .param("st", props.posting().statementTimeoutMs() + "ms")
                .query((rs, n) -> 1).list();
    }

    public void advisoryLock(String key) {
        requireTransaction();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))").param("k", key).query((rs, n) -> 1).list();
    }

    public Map<UUID, LockedAccount> lockInOrder(UUID workspaceId, Collection<UUID> accountIds) {
        requireTransaction();
        List<UUID> ordered = new ArrayList<>(accountIds.stream().distinct().toList());
        ordered.sort(LOCK_ORDER);
        for (UUID id : ordered) {
            jdbc.sql("SELECT account_id FROM account_balances WHERE account_id = :id AND workspace_id = :ws FOR UPDATE")
                    .param("id", id).param("ws", workspaceId)
                    .query((rs, n) -> 1).list();
        }
        Map<UUID, LockedAccount> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT a.id, a.workspace_id, a.code, a.name, a.type, a.normal_side, a.currency, a.status, a.allow_negative,
                               b.posted_minor, b.held_minor
                          FROM accounts a JOIN account_balances b ON b.account_id = a.id
                         WHERE a.id IN (:ids) AND a.workspace_id = :ws
                        """)
                .param("ids", ordered).param("ws", workspaceId)
                .query((rs, n) -> new LockedAccount(Sql.uuid(rs, "id"), Sql.uuid(rs, "workspace_id"), rs.getString("code"),
                        rs.getString("name"), rs.getString("type"), rs.getString("normal_side"), Sql.ccy(rs, "currency"),
                        rs.getString("status"), rs.getBoolean("allow_negative"), rs.getLong("posted_minor"),
                        rs.getLong("held_minor")))
                .list()
                .forEach(a -> out.put(a.id(), a));
        return out;
    }

    public void adjustHeld(UUID accountId, long delta, java.time.Instant at) {
        requireTransaction();
        jdbc.sql("""
                        UPDATE account_balances SET held_minor = held_minor + :d, version = version + 1, updated_at = :at
                         WHERE account_id = :id
                        """)
                .param("d", delta).param("id", accountId).param("at", Sql.ts(at))
                .update();
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("balance locks require an open transaction");
        }
    }
}
