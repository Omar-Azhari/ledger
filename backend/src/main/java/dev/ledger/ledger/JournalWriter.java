package dev.ledger.ledger;

import dev.ledger.common.Ids;
import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Appends a balanced journal transaction and updates the balance projection in the caller's
 * transaction. Callers must already hold the balance locks for every account in the legs
 * (see {@link BalanceLocks}); the {@code LockedAccount} map is the proof.
 *
 * <p>Checks here (balanced per currency, positive amounts, currency match, no overdraft,
 * overflow) duplicate database constraints on purpose: the application fails with a clear
 * message, the database guarantees the rule even if this code has a bug.
 */
@Component
public class JournalWriter {

    public enum Side { DEBIT, CREDIT }

    public record Leg(UUID accountId, Side side, long amountMinor) {
    }

    public record PostedJournal(UUID id, String reference) {
    }

    private final JdbcClient jdbc;

    public JournalWriter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public PostedJournal post(UUID workspaceId, UUID transferId, String kind, String description, List<Leg> legs,
                              Map<UUID, LockedAccount> locked, UUID actorId, UUID reversesJournalId, Instant at) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("journal posting requires an open transaction");
        }
        if (legs.size() < 2) {
            throw new IllegalArgumentException("a journal needs at least two legs");
        }
        Map<String, long[]> totals = new HashMap<>();
        Map<UUID, Long> postedAfter = new HashMap<>();
        for (Leg leg : legs) {
            LockedAccount account = locked.get(leg.accountId());
            if (account == null) {
                throw new IllegalStateException("account " + leg.accountId() + " is not locked by this transaction");
            }
            if (leg.amountMinor() <= 0) {
                throw new IllegalArgumentException("journal line amounts must be positive");
            }
            long[] t = totals.computeIfAbsent(account.currency(), c -> new long[2]);
            if (leg.side() == Side.DEBIT) {
                t[0] = Math.addExact(t[0], leg.amountMinor());
            } else {
                t[1] = Math.addExact(t[1], leg.amountMinor());
            }
            long current = postedAfter.getOrDefault(account.id(), account.postedMinor());
            long delta = leg.side().name().equals(account.normalSide()) ? leg.amountMinor() : -leg.amountMinor();
            long next = Math.addExact(current, delta);
            if (!account.allowNegative() && next - account.heldMinor() < 0) {
                throw new IllegalStateException("posting would overdraw account " + account.code());
            }
            postedAfter.put(account.id(), next);
        }
        totals.forEach((ccy, t) -> {
            if (t[0] != t[1]) {
                throw new IllegalArgumentException("journal unbalanced in " + ccy + ": debits " + t[0] + " credits " + t[1]);
            }
        });

        UUID journalId = Ids.newId(at);
        long seq = jdbc.sql("SELECT nextval('journal_reference_seq')").query(Long.class).single();
        String reference = String.format("SBX-JRN-%06d", seq);
        jdbc.sql("""
                        INSERT INTO journal_transactions (id, workspace_id, reference, kind, transfer_id, reverses_journal_id,
                                                          description, posted_at, created_by)
                        VALUES (:id, :ws, :ref, :kind, :transfer, :reverses, :description, :at, :actor)
                        """)
                .param("id", journalId).param("ws", workspaceId).param("ref", reference).param("kind", kind)
                .param("transfer", transferId).param("reverses", reversesJournalId)
                .param("description", description.length() > 200 ? description.substring(0, 200) : description)
                .param("at", Sql.ts(at)).param("actor", actorId)
                .update();
        short lineNo = 1;
        for (Leg leg : legs) {
            LockedAccount account = locked.get(leg.accountId());
            jdbc.sql("""
                            INSERT INTO journal_lines (id, journal_id, workspace_id, line_no, account_id, currency, side, amount_minor)
                            VALUES (:id, :journal, :ws, :line, :account, :ccy, :side, :amount)
                            """)
                    .param("id", Ids.newId(at)).param("journal", journalId).param("ws", workspaceId)
                    .param("line", lineNo++).param("account", account.id()).param("ccy", account.currency())
                    .param("side", leg.side().name()).param("amount", leg.amountMinor())
                    .update();
        }
        postedAfter.forEach((accountId, posted) -> jdbc.sql("""
                        UPDATE account_balances SET posted_minor = :posted, version = version + 1, updated_at = :at
                         WHERE account_id = :id
                        """)
                .param("posted", posted).param("at", Sql.ts(at)).param("id", accountId)
                .update());
        return new PostedJournal(journalId, reference);
    }
}
