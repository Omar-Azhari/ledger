package dev.ledger.risk;

import dev.ledger.common.ApiException;
import dev.ledger.common.Money;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One version of a workspace's risk rule set. Stored as JSON in {@code risk_rule_versions};
 * every edit creates a new version and risk cases record the version that produced them.
 * Amount thresholds are minor-unit digit strings per currency.
 */
public record RiskRules(LargeAmount largeAmount, Velocity velocity, RepeatedFailures repeatedFailures,
                        NewCounterparty newCounterparty) {

    public enum Action { REVIEW, BLOCK }

    public enum Severity { LOW, MEDIUM, HIGH }

    public record LargeAmount(boolean enabled, Map<String, String> thresholdMinor, Severity severity, Action action) {
    }

    public record Velocity(boolean enabled, int maxTransfers, int windowMinutes, Severity severity, Action action) {
    }

    public record RepeatedFailures(boolean enabled, int maxFailures, int windowMinutes, Severity severity, Action action) {
    }

    public record NewCounterparty(boolean enabled, Map<String, String> minAmountMinor, Severity severity, Action action) {
    }

    public static RiskRules defaults() {
        return new RiskRules(
                new LargeAmount(true, Map.of("USD", "1000000", "EUR", "1000000", "GBP", "800000", "JPY", "1500000"),
                        Severity.HIGH, Action.REVIEW),
                new Velocity(true, 5, 10, Severity.MEDIUM, Action.REVIEW),
                new RepeatedFailures(true, 3, 30, Severity.HIGH, Action.REVIEW),
                new NewCounterparty(true, Map.of("USD", "500000", "EUR", "500000", "GBP", "400000", "JPY", "750000"),
                        Severity.LOW, Action.REVIEW));
    }

    /** Validates bounds so a typo cannot disable review silently or create absurd windows. */
    public void validate() {
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (largeAmount == null || velocity == null || repeatedFailures == null || newCounterparty == null) {
            throw ApiException.field("rules", "All four rules must be present.");
        }
        checkAmounts("largeAmount.thresholdMinor", largeAmount.thresholdMinor(), errors);
        checkAmounts("newCounterparty.minAmountMinor", newCounterparty.minAmountMinor(), errors);
        if (velocity.maxTransfers() < 1 || velocity.maxTransfers() > 1000) {
            errors.add(new ApiException.FieldError("velocity.maxTransfers", "Must be between 1 and 1000."));
        }
        if (velocity.windowMinutes() < 1 || velocity.windowMinutes() > 1440) {
            errors.add(new ApiException.FieldError("velocity.windowMinutes", "Must be between 1 and 1440 minutes."));
        }
        if (repeatedFailures.maxFailures() < 1 || repeatedFailures.maxFailures() > 100) {
            errors.add(new ApiException.FieldError("repeatedFailures.maxFailures", "Must be between 1 and 100."));
        }
        if (repeatedFailures.windowMinutes() < 1 || repeatedFailures.windowMinutes() > 1440) {
            errors.add(new ApiException.FieldError("repeatedFailures.windowMinutes", "Must be between 1 and 1440 minutes."));
        }
        if (largeAmount.severity() == null || velocity.severity() == null || repeatedFailures.severity() == null
                || newCounterparty.severity() == null || largeAmount.action() == null || velocity.action() == null
                || repeatedFailures.action() == null || newCounterparty.action() == null) {
            errors.add(new ApiException.FieldError("rules", "Every rule needs a severity and an action."));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
    }

    private static void checkAmounts(String field, Map<String, String> amounts, List<ApiException.FieldError> errors) {
        if (amounts == null || amounts.isEmpty()) {
            errors.add(new ApiException.FieldError(field, "Set at least one currency threshold."));
            return;
        }
        amounts.forEach((ccy, v) -> {
            try {
                Money.parseTransferAmount(v, field + "." + ccy);
            } catch (ApiException e) {
                errors.add(new ApiException.FieldError(field + "." + ccy, "Must be a positive minor-unit amount."));
            }
        });
    }
}
