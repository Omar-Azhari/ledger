package dev.ledger.transfers;

import dev.ledger.accounts.AccountRepository;
import dev.ledger.common.Currencies;
import dev.ledger.common.Money;
import dev.ledger.identity.Actor;
import dev.ledger.ledger.LockedAccount;
import dev.ledger.risk.RiskEngine;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Server-side validation for the transfer form's confirmation step. Read-only and lock-free:
 * it predicts the outcome from current state, and the real posting re-checks everything under
 * locks, so a preview can be wrong only when the state changes in between.
 */
@Component
public class TransferPreview {

    public record Problem(String field, String code, String message) {
    }

    public record Preview(boolean valid, List<Problem> problems, String predictedOutcome, String sourceAvailableMinor,
                          String sourceAvailableAfterMinor, int scale, List<RiskEngine.Finding> riskFindings) {
    }

    private final AccountRepository accounts;
    private final RiskEngine risk;
    private final Currencies currencies;
    private final TransactionTemplate tx;
    private final Clock clock;

    public TransferPreview(AccountRepository accounts, RiskEngine risk, Currencies currencies, TransactionTemplate tx, Clock clock) {
        this.accounts = accounts;
        this.risk = risk;
        this.currencies = currencies;
        this.tx = tx;
        this.clock = clock;
    }

    public Preview preview(UUID sourceId, UUID destinationId, String currency, long amountMinor, Actor actor) {
        return tx.execute(status -> {
            status.setRollbackOnly();
            List<Problem> problems = new ArrayList<>();
            var src = accounts.find(actor.workspaceId(), sourceId).orElse(null);
            var dst = accounts.find(actor.workspaceId(), destinationId).orElse(null);
            if (src == null) {
                problems.add(new Problem("sourceAccountId", "SOURCE_NOT_FOUND", "Source account does not exist in this workspace."));
            }
            if (dst == null) {
                problems.add(new Problem("destinationAccountId", "DESTINATION_NOT_FOUND", "Destination account does not exist in this workspace."));
            }
            if (src == null || dst == null) {
                return new Preview(false, problems, "INVALID", null, null, 0, List.of());
            }
            int scale = currencies.scale(src.currency());
            if (src.id().equals(dst.id())) {
                problems.add(new Problem("destinationAccountId", "SAME_ACCOUNT", "Source and destination must be different accounts."));
            }
            if (!src.currency().equals(currency) || !dst.currency().equals(currency)) {
                problems.add(new Problem("currency", "CURRENCY_MISMATCH", "Both accounts must be in " + currency + " ("
                        + src.code() + " is " + src.currency() + ", " + dst.code() + " is " + dst.currency() + ")."));
            }
            if (!"CUSTOMER".equals(src.type()) || !"CUSTOMER".equals(dst.type())) {
                problems.add(new Problem("sourceAccountId", "ACCOUNT_TYPE_NOT_ALLOWED", "Transfers move funds between customer accounts only."));
            }
            if (!"ACTIVE".equals(src.status())) {
                problems.add(new Problem("sourceAccountId", "SOURCE_ACCOUNT_" + src.status(), src.code() + " is " + src.status().toLowerCase() + "."));
            }
            if (!"ACTIVE".equals(dst.status())) {
                problems.add(new Problem("destinationAccountId", "DESTINATION_ACCOUNT_" + dst.status(), dst.code() + " is " + dst.status().toLowerCase() + "."));
            }
            if (src.availableMinor() < amountMinor) {
                problems.add(new Problem("amountMinor", "INSUFFICIENT_FUNDS", "Available " + Money.format(src.availableMinor(), scale)
                        + " " + src.currency() + " is less than the amount."));
            }
            List<RiskEngine.Finding> findings = List.of();
            String outcome = "POSTED";
            if (problems.isEmpty()) {
                var a = risk.evaluate(actor.workspaceId(), asLocked(src), asLocked(dst), amountMinor, currency, clock.instant());
                findings = a.findings();
                outcome = switch (a.decision()) {
                    case ALLOW -> "POSTED";
                    case REVIEW -> "PENDING_REVIEW";
                    case BLOCK -> "REJECTED";
                };
            } else {
                outcome = problems.stream().anyMatch(p -> p.code().equals("INSUFFICIENT_FUNDS") || p.code().contains("ACCOUNT_"))
                        && problems.stream().noneMatch(p -> p.code().equals("CURRENCY_MISMATCH") || p.code().equals("SAME_ACCOUNT")
                        || p.code().equals("ACCOUNT_TYPE_NOT_ALLOWED")) ? "FAILED" : "INVALID";
            }
            return new Preview(problems.isEmpty(), problems, outcome, Long.toString(src.availableMinor()),
                    Long.toString(src.availableMinor() - amountMinor), scale, findings);
        });
    }

    private static LockedAccount asLocked(AccountRepository.AccountRow a) {
        return new LockedAccount(a.id(), a.workspaceId(), a.code(), a.name(), a.type(), a.normalSide(), a.currency(), a.status(),
                a.allowNegative(), a.postedMinor(), a.heldMinor());
    }
}
