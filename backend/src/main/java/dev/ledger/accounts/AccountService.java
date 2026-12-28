package dev.ledger.accounts;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.Currencies;
import dev.ledger.common.Ids;
import dev.ledger.common.TransientRetry;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.ledger.BalanceLocks;
import dev.ledger.ledger.LockedAccount;
import dev.ledger.transfers.TransferCommand;
import dev.ledger.transfers.TransferService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Account lifecycle. Balances are never edited directly: the only way to change a balance is
 * a journal posting (funding, transfer or reversal).
 *
 * <p>State rules: ACTIVE to FROZEN and back; ACTIVE or FROZEN to CLOSED only with zero posted
 * balance, no holds and no transfer waiting for review. CLOSED is terminal (also enforced by a
 * trigger). Status changes take the same balance-row lock as postings, so a freeze and a
 * transfer on the same account are serialised.
 */
@Service
public class AccountService {

    public enum StatusAction { FREEZE, UNFREEZE, CLOSE }

    private final TransactionTemplate tx;
    private final TransientRetry retry;
    private final AccountRepository accounts;
    private final BalanceLocks locks;
    private final AuditLog audit;
    private final Currencies currencies;
    private final TransferService transfers;
    private final Clock clock;

    public AccountService(TransactionTemplate tx, TransientRetry retry, AccountRepository accounts, BalanceLocks locks,
                          AuditLog audit, Currencies currencies, TransferService transfers, Clock clock) {
        this.tx = tx;
        this.retry = retry;
        this.accounts = accounts;
        this.locks = locks;
        this.audit = audit;
        this.currencies = currencies;
        this.transfers = transfers;
        this.clock = clock;
    }

    public UUID create(String name, String currency, Actor actor) {
        return createAt(name, currency, actor, clock.instant());
    }

    public UUID createAt(String name, String currency, Actor actor, Instant at) {
        requireAdmin(actor);
        String cleanName = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        if (cleanName.isEmpty() || cleanName.length() > 80) {
            throw ApiException.field("name", "Name is required (1 to 80 characters).");
        }
        Currencies.Currency ccy = currencies.require(currency, "currency");
        return tx.execute(status -> {
            accounts.ensureFunding(actor.workspaceId(), ccy.code(), ccy.name(), at);
            UUID id = Ids.newId(at);
            String code = accounts.nextCustomerCode();
            accounts.insert(id, actor.workspaceId(), code, cleanName, "CUSTOMER", "CREDIT", ccy.code(), false, actor.userId(), at);
            audit.recordAt(actor, "account.created", "account", id.toString(),
                    Map.of("code", code, "name", cleanName, "currency", ccy.code()), at);
            return id;
        });
    }

    public TransferService.CreateOutcome fund(UUID accountId, long amountMinor, String idempotencyKey, String externalReference,
                                              String memo, Actor actor, Instant fixedAt) {
        requireAdmin(actor);
        var account = accounts.find(actor.workspaceId(), accountId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found."));
        if (!"CUSTOMER".equals(account.type())) {
            throw ApiException.unprocessable("ACCOUNT_TYPE_NOT_ALLOWED", "Only customer accounts can be funded.");
        }
        var funding = tx.execute(s -> accounts.ensureFunding(actor.workspaceId(), account.currency(),
                currencies.require(account.currency(), "currency").name(), fixedAt != null ? fixedAt : clock.instant()));
        return transfers.createAt(new TransferCommand("FUNDING", funding.id(), account.id(), account.currency(), amountMinor, memo,
                externalReference, idempotencyKey), actor, fixedAt);
    }

    public void changeStatus(UUID accountId, StatusAction action, String reason, Actor actor) {
        changeStatusAt(accountId, action, reason, actor, clock.instant());
    }

    public void changeStatusAt(UUID accountId, StatusAction action, String reason, Actor actor, Instant at) {
        requireAdmin(actor);
        if (reason == null || reason.trim().length() < 5 || reason.trim().length() > 200) {
            throw ApiException.field("reason", "Give a reason between 5 and 200 characters.");
        }
        String why = reason.trim();
        retry.run("account.status", () -> tx.execute(status -> {
            locks.applyTimeouts();
            Map<UUID, LockedAccount> locked = locks.lockInOrder(actor.workspaceId(), List.of(accountId));
            LockedAccount a = locked.get(accountId);
            if (a == null) {
                throw ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found.");
            }
            if (a.isFunding()) {
                throw ApiException.unprocessable("SYSTEM_ACCOUNT", "The funding clearing account is managed by the system.");
            }
            String target = switch (action) {
                case FREEZE -> {
                    if (!"ACTIVE".equals(a.status())) {
                        throw ApiException.conflict("INVALID_STATE", "Only active accounts can be frozen.");
                    }
                    yield "FROZEN";
                }
                case UNFREEZE -> {
                    if (!"FROZEN".equals(a.status())) {
                        throw ApiException.conflict("INVALID_STATE", "Only frozen accounts can be unfrozen.");
                    }
                    yield "ACTIVE";
                }
                case CLOSE -> {
                    if ("CLOSED".equals(a.status())) {
                        throw ApiException.conflict("INVALID_STATE", "The account is already closed.");
                    }
                    if (a.postedMinor() != 0 || a.heldMinor() != 0) {
                        throw ApiException.unprocessable("BALANCE_NOT_ZERO",
                                "Close requires a zero posted balance and no holds. Move the remaining funds out first.");
                    }
                    if (accounts.countPendingInvolving(a.id()) > 0) {
                        throw ApiException.unprocessable("PENDING_REVIEW_EXISTS",
                                "A transfer involving this account is waiting for risk review.");
                    }
                    yield "CLOSED";
                }
            };
            accounts.updateStatus(a.id(), target, why, at);
            audit.recordAt(actor, "account." + action.name().toLowerCase(), "account", a.id().toString(),
                    Map.of("code", a.code(), "from", a.status(), "to", target, "reason", why), at);
            return null;
        }));
    }

    private static void requireAdmin(Actor actor) {
        if (!actor.role().atLeast(Role.ADMIN)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Managing accounts requires the admin role.");
        }
    }
}
