package dev.ledger.transfers;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.Currencies;
import dev.ledger.common.Ids;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Money;
import dev.ledger.common.TransientRetry;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.ledger.BalanceLocks;
import dev.ledger.ledger.JournalWriter;
import dev.ledger.ledger.JournalWriter.Leg;
import dev.ledger.ledger.JournalWriter.Side;
import dev.ledger.ledger.LockedAccount;
import dev.ledger.outbox.OutboxWriter;
import dev.ledger.risk.RiskEngine;
import dev.ledger.transfers.TransferRepository.TransferRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Transfer lifecycle: create (with idempotency, risk evaluation and atomic posting), risk
 * decisions, and compensating reversals.
 *
 * <p>Every public operation is one database transaction (READ COMMITTED) wrapped in
 * {@link TransientRetry}. Inside it the order is always: timeouts, coarse lock (idempotency
 * advisory lock, or the case/transfer row), account balance locks in {@link BalanceLocks#LOCK_ORDER},
 * re-read state, decide, then append journal, projection, transfer state, outbox event and audit.
 */
@Service
public class TransferService {

    public record CreateOutcome(UUID transferId, boolean replayed, boolean conflict, String existingReference) {
    }

    public enum Decision { APPROVE, REJECT }

    private final TransactionTemplate tx;
    private final TransientRetry retry;
    private final TransferRepository transfers;
    private final BalanceLocks locks;
    private final JournalWriter journal;
    private final RiskEngine risk;
    private final OutboxWriter outbox;
    private final AuditLog audit;
    private final Currencies currencies;
    private final JsonMapper json;
    private final Clock clock;
    private final LedgerProperties props;

    public TransferService(TransactionTemplate tx, TransientRetry retry, TransferRepository transfers, BalanceLocks locks,
                           JournalWriter journal, RiskEngine risk, OutboxWriter outbox, AuditLog audit,
                           Currencies currencies, JsonMapper json, Clock clock, LedgerProperties props) {
        this.tx = tx;
        this.retry = retry;
        this.transfers = transfers;
        this.locks = locks;
        this.journal = journal;
        this.risk = risk;
        this.outbox = outbox;
        this.audit = audit;
        this.currencies = currencies;
        this.json = json;
        this.clock = clock;
        this.props = props;
    }

    // ------------------------------------------------------------------------------------------
    // Create
    // ------------------------------------------------------------------------------------------

    public CreateOutcome create(TransferCommand command, Actor actor) {
        return createAt(command, actor, null);
    }

    /**
     * Same as {@link #create} with an explicit server timestamp. Used only by the demo seeder to
     * build a dated history through the real posting path; API requests always pass null.
     */
    public CreateOutcome createAt(TransferCommand command, Actor actor, Instant fixedAt) {
        if ("FUNDING".equals(command.kind()) && !actor.role().atLeast(Role.ADMIN)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Funding an account requires the admin role.");
        }
        String hash = RequestHasher.hash(command);
        CreateOutcome outcome = retry.run("transfer.create", () -> tx.execute(status ->
                createInTransaction(command, hash, actor, fixedAt != null ? fixedAt : clock.instant())));
        if (outcome.conflict()) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                    "This idempotency key was already used for a different request (" + outcome.existingReference()
                            + "). Generate a new key for a new transfer.",
                    Map.of("existingTransferId", outcome.transferId().toString(), "existingReference", outcome.existingReference()));
        }
        return outcome;
    }

    private CreateOutcome createInTransaction(TransferCommand c, String hash, Actor actor, Instant at) {
        UUID ws = actor.workspaceId();
        locks.applyTimeouts();
        locks.advisoryLock("idem:" + ws + ":" + c.idempotencyKey());

        var existing = transfers.findByKey(ws, c.idempotencyKey());
        if (existing.isPresent()) {
            TransferRow t = existing.get();
            boolean same = t.requestHash().equals(hash);
            transfers.insertAttempt(ws, c.idempotencyKey(), hash, t.id(), same ? "REPLAYED" : "CONFLICT", actor.userId(),
                    actor.requestId(), at);
            return new CreateOutcome(t.id(), same, !same, t.reference());
        }

        if (c.sourceAccountId().equals(c.destinationAccountId())) {
            throw ApiException.unprocessable("SAME_ACCOUNT", "Source and destination must be different accounts.");
        }
        currencies.require(c.currency(), "currency");

        Map<UUID, LockedAccount> locked = locks.lockInOrder(ws, List.of(c.sourceAccountId(), c.destinationAccountId()));
        LockedAccount src = locked.get(c.sourceAccountId());
        LockedAccount dst = locked.get(c.destinationAccountId());
        if (src == null) {
            throw ApiException.unprocessable("SOURCE_NOT_FOUND", "Source account does not exist in this workspace.");
        }
        if (dst == null) {
            throw ApiException.unprocessable("DESTINATION_NOT_FOUND", "Destination account does not exist in this workspace.");
        }
        if (!src.currency().equals(c.currency()) || !dst.currency().equals(c.currency())) {
            throw ApiException.unprocessable("CURRENCY_MISMATCH", "Transfer currency " + c.currency() + " must match both accounts ("
                    + src.code() + " is " + src.currency() + ", " + dst.code() + " is " + dst.currency()
                    + "). Foreign exchange is not supported.");
        }
        if ("TRANSFER".equals(c.kind()) && (!src.isCustomer() || !dst.isCustomer())) {
            throw ApiException.unprocessable("ACCOUNT_TYPE_NOT_ALLOWED", "Transfers move funds between customer accounts only.");
        }
        if ("FUNDING".equals(c.kind()) && (!src.isFunding() || !dst.isCustomer())) {
            throw ApiException.unprocessable("ACCOUNT_TYPE_NOT_ALLOWED", "Funding must come from the funding clearing account into a customer account.");
        }

        UUID id = Ids.newId(at);
        String reference = transfers.nextReference(c.kind());
        TransferRow base = new TransferRow(id, ws, reference, c.kind(), src.id(), dst.id(), c.currency(), c.amountMinor(),
                blankToNull(c.memo()), blankToNull(c.externalReference()), null, null, null, c.idempotencyKey(), hash,
                actor.userId(), at, at, null, null);

        String failure = statusFailure(src, dst);
        if (failure != null) {
            return finishFailed(base, failure, failureText(failure, src, dst), actor, at);
        }

        RiskEngine.Assessment assessment = "TRANSFER".equals(c.kind())
                ? risk.evaluate(ws, src, dst, c.amountMinor(), c.currency(), at)
                : RiskEngine.Assessment.allow(0);

        if (assessment.decision() == RiskEngine.Decision.BLOCK) {
            TransferRow row = with(base, "REJECTED", "RISK_BLOCKED", "Blocked by risk rules: " + ruleList(assessment), null);
            transfers.insert(row);
            transfers.insertRiskCase(Ids.newId(at), ws, id, "AUTO_REJECTED", assessment.severity().name(), assessment.ruleVersion(),
                    findingsJson(assessment), at, "Automatically rejected by a BLOCK rule.");
            emit(row, "transfer.rejected", src, dst, null, at);
            transfers.insertAttempt(ws, c.idempotencyKey(), hash, id, "CREATED", actor.userId(), actor.requestId(), at);
            audit.recordAt(actor, "transfer.rejected_by_rule", "transfer", id.toString(),
                    Map.of("reference", reference, "rules", ruleList(assessment)), at);
            return new CreateOutcome(id, false, false, reference);
        }

        if (src.isCustomer() && src.availableMinor() < c.amountMinor()) {
            int scale = currencies.scale(c.currency());
            return finishFailed(base, "INSUFFICIENT_FUNDS", "Available " + Money.format(src.availableMinor(), scale) + " "
                    + c.currency() + " in " + src.code() + " is less than " + Money.format(c.amountMinor(), scale) + " " + c.currency()
                    + ".", actor, at);
        }

        if (assessment.decision() == RiskEngine.Decision.REVIEW) {
            TransferRow row = with(base, "PENDING_REVIEW", null, null, null);
            transfers.insert(row);
            transfers.insertHold(Ids.newId(at), ws, id, src.id(), c.currency(), c.amountMinor(), at);
            locks.adjustHeld(src.id(), c.amountMinor(), at);
            UUID caseId = Ids.newId(at);
            transfers.insertRiskCase(caseId, ws, id, "OPEN", assessment.severity().name(), assessment.ruleVersion(),
                    findingsJson(assessment), at, null);
            emit(row, "transfer.held", src, dst, null, at);
            transfers.insertAttempt(ws, c.idempotencyKey(), hash, id, "CREATED", actor.userId(), actor.requestId(), at);
            audit.recordAt(actor, "transfer.held_for_review", "transfer", id.toString(),
                    Map.of("reference", reference, "riskCaseId", caseId.toString(), "rules", ruleList(assessment),
                            "amountMinor", Long.toString(c.amountMinor()), "currency", c.currency()), at);
            return new CreateOutcome(id, false, false, reference);
        }

        TransferRow row = with(base, "POSTED", null, null, at);
        transfers.insert(row);
        JournalWriter.PostedJournal posted = journal.post(ws, id, c.kind(), describe(c.kind(), src, dst, reference),
                List.of(new Leg(src.id(), Side.DEBIT, c.amountMinor()), new Leg(dst.id(), Side.CREDIT, c.amountMinor())),
                locked, actor.userId(), null, at);
        emit(row, "transfer.posted", src, dst, posted.reference(), at);
        transfers.insertAttempt(ws, c.idempotencyKey(), hash, id, "CREATED", actor.userId(), actor.requestId(), at);
        audit.recordAt(actor, "FUNDING".equals(c.kind()) ? "account.funded" : "transfer.posted", "transfer", id.toString(),
                Map.of("reference", reference, "journal", posted.reference(), "amountMinor", Long.toString(c.amountMinor()),
                        "currency", c.currency()), at);
        return new CreateOutcome(id, false, false, reference);
    }

    private CreateOutcome finishFailed(TransferRow base, String code, String detail, Actor actor, Instant at) {
        TransferRow row = with(base, "FAILED", code, detail, null);
        transfers.insert(row);
        outbox.append(row.workspaceId(), "transfer", row.id(), "transfer.failed", eventData(row, null, null, null), at);
        transfers.insertAttempt(row.workspaceId(), row.idempotencyKey(), row.requestHash(), row.id(), "CREATED",
                actor.userId(), actor.requestId(), at);
        audit.recordAt(actor, "transfer.failed", "transfer", row.id().toString(),
                Map.of("reference", row.reference(), "code", code), at);
        return new CreateOutcome(row.id(), false, false, row.reference());
    }

    // ------------------------------------------------------------------------------------------
    // Risk decisions
    // ------------------------------------------------------------------------------------------

    public UUID decide(UUID caseId, Decision decision, String reason, Actor actor) {
        return decideAt(caseId, decision, reason, actor, null);
    }

    /** Same as {@link #decide} with an explicit timestamp; only the demo seeder passes one. */
    public UUID decideAt(UUID caseId, Decision decision, String reason, Actor actor, Instant fixedAt) {
        if (!actor.role().atLeast(Role.REVIEWER)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Risk decisions require the reviewer role.");
        }
        if (decision == Decision.REJECT && (reason == null || reason.trim().length() < 5)) {
            throw ApiException.field("reason", "Give a reason of at least 5 characters for a rejection.");
        }
        return retry.run("risk.decide", () -> tx.execute(status -> decideInTransaction(caseId, decision, trim(reason), actor,
                fixedAt != null ? fixedAt : clock.instant())));
    }

    private UUID decideInTransaction(UUID caseId, Decision decision, String reason, Actor actor, Instant at) {
        UUID ws = actor.workspaceId();
        locks.applyTimeouts();
        var riskCase = transfers.lockRiskCase(ws, caseId)
                .orElseThrow(() -> ApiException.notFound("RISK_CASE_NOT_FOUND", "Risk case not found."));
        if (!"OPEN".equals(riskCase.status())) {
            throw ApiException.conflict("CASE_ALREADY_DECIDED", "This case was already decided (" + riskCase.status().toLowerCase() + ").");
        }
        TransferRow t = transfers.lock(ws, riskCase.transferId()).orElseThrow();
        if (t.createdBy().equals(actor.userId())) {
            throw ApiException.forbidden("SEPARATION_OF_DUTY",
                    "You created this transfer, so a different reviewer must decide it.");
        }
        var hold = transfers.activeHold(t.id()).orElseThrow(() -> new IllegalStateException("held transfer without active hold"));
        Map<UUID, LockedAccount> locked = locks.lockInOrder(ws, List.of(t.sourceAccountId(), t.destinationAccountId()));
        LockedAccount src = locked.get(t.sourceAccountId());
        LockedAccount dst = locked.get(t.destinationAccountId());

        if (decision == Decision.REJECT) {
            transfers.resolveHold(hold.id(), "RELEASED", at);
            locks.adjustHeld(src.id(), -hold.amountMinor(), at);
            transfers.markFinal(t.id(), "REJECTED", "RISK_REJECTED", "Rejected in review: " + reason, at);
            transfers.decideRiskCase(caseId, "REJECTED", actor.userId(), reason, "Hold released; nothing posted.", at);
            emit(with(t, "REJECTED", "RISK_REJECTED", null, null), "transfer.rejected", src, dst, null, at);
            audit.recordAt(actor, "risk.rejected", "transfer", t.id().toString(),
                    Map.of("reference", t.reference(), "riskCaseId", caseId.toString(), "reason", reason), at);
            return t.id();
        }

        String failure = statusFailure(src, dst);
        if (failure != null) {
            String detail = failureText(failure, src, dst);
            transfers.resolveHold(hold.id(), "RELEASED", at);
            locks.adjustHeld(src.id(), -hold.amountMinor(), at);
            transfers.markFinal(t.id(), "FAILED", failure, "Approved, but posting failed: " + detail, at);
            transfers.decideRiskCase(caseId, "APPROVED", actor.userId(), reason, "Posting failed: " + detail, at);
            emit(with(t, "FAILED", failure, null, null), "transfer.failed", src, dst, null, at);
            audit.recordAt(actor, "risk.approved_posting_failed", "transfer", t.id().toString(),
                    Map.of("reference", t.reference(), "riskCaseId", caseId.toString(), "code", failure), at);
            return t.id();
        }

        // Release the hold before posting: posted - held stays non-negative at every statement.
        transfers.resolveHold(hold.id(), "CAPTURED", at);
        locks.adjustHeld(src.id(), -hold.amountMinor(), at);
        locked.put(src.id(), src.withHeldDelta(-hold.amountMinor()));
        JournalWriter.PostedJournal posted = journal.post(ws, t.id(), t.kind(), describe(t.kind(), src, dst, t.reference()),
                List.of(new Leg(src.id(), Side.DEBIT, t.amountMinor()), new Leg(dst.id(), Side.CREDIT, t.amountMinor())),
                locked, actor.userId(), null, at);
        transfers.markPosted(t.id(), at);
        transfers.decideRiskCase(caseId, "APPROVED", actor.userId(), reason, "Posted as " + posted.reference() + ".", at);
        emit(with(t, "POSTED", null, null, at), "transfer.posted", src, dst, posted.reference(), at);
        Map<String, Object> details = new HashMap<>();
        details.put("reference", t.reference());
        details.put("riskCaseId", caseId.toString());
        details.put("journal", posted.reference());
        if (reason != null) {
            details.put("reason", reason);
        }
        audit.recordAt(actor, "risk.approved", "transfer", t.id().toString(), details, at);
        return t.id();
    }

    // ------------------------------------------------------------------------------------------
    // Reversal
    // ------------------------------------------------------------------------------------------

    public UUID reverse(UUID transferId, String reason, Actor actor) {
        return reverseAt(transferId, reason, actor, null);
    }

    public UUID reverseAt(UUID transferId, String reason, Actor actor, Instant fixedAt) {
        if (!actor.role().atLeast(Role.REVIEWER)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Reversals require the reviewer role.");
        }
        if (reason == null || reason.trim().length() < 5) {
            throw ApiException.field("reason", "Give a reason of at least 5 characters for the reversal.");
        }
        return retry.run("transfer.reverse", () -> tx.execute(status -> reverseInTransaction(transferId, reason.trim(), actor,
                fixedAt != null ? fixedAt : clock.instant())));
    }

    private UUID reverseInTransaction(UUID transferId, String reason, Actor actor, Instant at) {
        UUID ws = actor.workspaceId();
        locks.applyTimeouts();
        TransferRow t = transfers.lock(ws, transferId)
                .orElseThrow(() -> ApiException.notFound("TRANSFER_NOT_FOUND", "Transfer not found."));
        if ("REVERSED".equals(t.state())) {
            throw ApiException.conflict("ALREADY_REVERSED", "This transfer was already reversed.");
        }
        if (!"POSTED".equals(t.state())) {
            throw ApiException.unprocessable("NOT_REVERSIBLE", "Only posted transfers can be reversed. This one is "
                    + t.state().toLowerCase().replace('_', ' ') + ".");
        }
        if ("FUNDING".equals(t.kind()) && !actor.role().atLeast(Role.ADMIN)) {
            throw ApiException.forbidden("ROLE_REQUIRED", "Reversing a funding entry requires the admin role.");
        }
        if (t.postedAt().isBefore(at.minus(Duration.ofDays(props.posting().reversalWindowDays())))) {
            throw ApiException.unprocessable("REVERSAL_WINDOW_EXPIRED",
                    "Transfers can be reversed within " + props.posting().reversalWindowDays() + " days of posting.");
        }
        Map<UUID, LockedAccount> locked = locks.lockInOrder(ws, List.of(t.sourceAccountId(), t.destinationAccountId()));
        LockedAccount src = locked.get(t.sourceAccountId());
        LockedAccount dst = locked.get(t.destinationAccountId());
        if (!src.isActive() || !dst.isActive()) {
            LockedAccount blocked = !src.isActive() ? src : dst;
            throw ApiException.unprocessable("ACCOUNT_NOT_ACTIVE", "Account " + blocked.code() + " is "
                    + blocked.status().toLowerCase() + "; unfreeze it before reversing.");
        }
        if (dst.isCustomer() && dst.availableMinor() < t.amountMinor()) {
            int scale = currencies.scale(t.currency());
            throw ApiException.unprocessable("REVERSAL_INSUFFICIENT_FUNDS", dst.code() + " has "
                    + Money.format(dst.availableMinor(), scale) + " " + t.currency() + " available, less than the "
                    + Money.format(t.amountMinor(), scale) + " " + t.currency() + " to return.");
        }
        UUID original = transfers.postingJournalId(t.id()).orElseThrow();
        JournalWriter.PostedJournal reversal = journal.post(ws, t.id(), "REVERSAL",
                "Reversal of " + t.reference() + ": " + reason,
                List.of(new Leg(dst.id(), Side.DEBIT, t.amountMinor()), new Leg(src.id(), Side.CREDIT, t.amountMinor())),
                locked, actor.userId(), original, at);
        transfers.markReversed(t.id(), at);
        emit(with(t, "REVERSED", null, null, t.postedAt()), "transfer.reversed", src, dst, reversal.reference(), at);
        audit.recordAt(actor, "transfer.reversed", "transfer", t.id().toString(),
                Map.of("reference", t.reference(), "reversalJournal", reversal.reference(), "reason", reason), at);
        return t.id();
    }

    // ------------------------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------------------------

    private static String statusFailure(LockedAccount src, LockedAccount dst) {
        if ("CLOSED".equals(src.status())) {
            return "SOURCE_ACCOUNT_CLOSED";
        }
        if ("FROZEN".equals(src.status())) {
            return "SOURCE_ACCOUNT_FROZEN";
        }
        if ("CLOSED".equals(dst.status())) {
            return "DESTINATION_ACCOUNT_CLOSED";
        }
        if ("FROZEN".equals(dst.status())) {
            return "DESTINATION_ACCOUNT_FROZEN";
        }
        return null;
    }

    private static String failureText(String code, LockedAccount src, LockedAccount dst) {
        return switch (code) {
            case "SOURCE_ACCOUNT_CLOSED" -> "Source account " + src.code() + " is closed.";
            case "SOURCE_ACCOUNT_FROZEN" -> "Source account " + src.code() + " is frozen.";
            case "DESTINATION_ACCOUNT_CLOSED" -> "Destination account " + dst.code() + " is closed.";
            case "DESTINATION_ACCOUNT_FROZEN" -> "Destination account " + dst.code() + " is frozen.";
            default -> code;
        };
    }

    private void emit(TransferRow t, String type, LockedAccount src, LockedAccount dst, String journalReference, Instant at) {
        outbox.append(t.workspaceId(), "transfer", t.id(), type, eventData(t, src, dst, journalReference), at);
    }

    private static Map<String, Object> eventData(TransferRow t, LockedAccount src, LockedAccount dst, String journalReference) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("transferId", t.id().toString());
        data.put("reference", t.reference());
        data.put("kind", t.kind());
        data.put("state", t.state());
        data.put("currency", t.currency());
        data.put("amountMinor", Long.toString(t.amountMinor()));
        data.put("sourceAccountId", t.sourceAccountId().toString());
        data.put("destinationAccountId", t.destinationAccountId().toString());
        if (src != null) {
            data.put("sourceAccountCode", src.code());
            data.put("sourceAccountType", src.type());
        }
        if (dst != null) {
            data.put("destinationAccountCode", dst.code());
            data.put("destinationAccountType", dst.type());
        }
        if (journalReference != null) {
            data.put("journalReference", journalReference);
        }
        if (t.failureCode() != null) {
            data.put("failureCode", t.failureCode());
        }
        return data;
    }

    private String findingsJson(RiskEngine.Assessment assessment) {
        return json.writeValueAsString(assessment.findings());
    }

    private static String ruleList(RiskEngine.Assessment a) {
        return String.join(", ", a.findings().stream().map(RiskEngine.Finding::rule).toList());
    }

    private static String describe(String kind, LockedAccount src, LockedAccount dst, String reference) {
        return switch (kind) {
            case "FUNDING" -> "Simulated opening balance " + reference + " into " + dst.code();
            default -> "Transfer " + reference + " from " + src.code() + " to " + dst.code();
        };
    }

    private static TransferRow with(TransferRow b, String state, String code, String detail, Instant postedAt) {
        return new TransferRow(b.id(), b.workspaceId(), b.reference(), b.kind(), b.sourceAccountId(), b.destinationAccountId(),
                b.currency(), b.amountMinor(), b.memo(), b.externalReference(), state, code, detail, b.idempotencyKey(),
                b.requestHash(), b.createdBy(), b.createdAt(), b.updatedAt(), postedAt, b.reversedAt());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
