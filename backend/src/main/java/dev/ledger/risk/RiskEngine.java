package dev.ledger.risk;

import dev.ledger.common.Currencies;
import dev.ledger.common.Money;
import dev.ledger.common.Sql;
import dev.ledger.ledger.LockedAccount;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Evaluates the active rule version for a customer transfer before anything is posted.
 *
 * <p>Called after the source balance row is locked, so velocity and failure counts for one
 * source account are evaluated serially and cannot be raced by parallel requests.
 * Every finding carries a readable explanation with the actual numbers.
 */
@Component
public class RiskEngine {

    public enum Decision { ALLOW, REVIEW, BLOCK }

    public record Finding(String rule, RiskRules.Severity severity, RiskRules.Action action, String explanation) {
    }

    public record Assessment(Decision decision, RiskRules.Severity severity, List<Finding> findings, int ruleVersion) {
        public static Assessment allow(int version) {
            return new Assessment(Decision.ALLOW, null, List.of(), version);
        }
    }

    private final JdbcClient jdbc;
    private final RiskRuleRepository rules;
    private final Currencies currencies;

    public RiskEngine(JdbcClient jdbc, RiskRuleRepository rules, Currencies currencies) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.currencies = currencies;
    }

    public Assessment evaluate(UUID workspaceId, LockedAccount source, LockedAccount destination, long amountMinor,
                               String currency, Instant at) {
        RiskRuleRepository.RuleVersion active = rules.active(workspaceId)
                .orElseThrow(() -> new IllegalStateException("workspace has no risk rule version"));
        RiskRules r = active.rules();
        int scale = currencies.scale(currency);
        List<Finding> findings = new ArrayList<>();

        if (r.largeAmount().enabled() && r.largeAmount().thresholdMinor().containsKey(currency)) {
            long threshold = Long.parseLong(r.largeAmount().thresholdMinor().get(currency));
            if (amountMinor >= threshold) {
                findings.add(new Finding("LARGE_AMOUNT", r.largeAmount().severity(), r.largeAmount().action(),
                        "Amount " + Money.format(amountMinor, scale) + " " + currency + " is at or above the review threshold of "
                                + Money.format(threshold, scale) + " " + currency + "."));
            }
        }

        if (r.velocity().enabled()) {
            Instant since = at.minus(Duration.ofMinutes(r.velocity().windowMinutes()));
            long recent = jdbc.sql("""
                            SELECT count(*) FROM transfers
                             WHERE source_account_id = :src AND kind = 'TRANSFER' AND created_at > :since AND created_at <= :at
                            """)
                    .param("src", source.id()).param("since", Sql.ts(since)).param("at", Sql.ts(at))
                    .query(Long.class).single();
            if (recent >= r.velocity().maxTransfers()) {
                findings.add(new Finding("VELOCITY", r.velocity().severity(), r.velocity().action(),
                        "This would be transfer " + (recent + 1) + " from " + source.code() + " within "
                                + r.velocity().windowMinutes() + " minutes; the limit before review is "
                                + r.velocity().maxTransfers() + "."));
            }
        }

        if (r.repeatedFailures().enabled()) {
            Instant since = at.minus(Duration.ofMinutes(r.repeatedFailures().windowMinutes()));
            long failures = jdbc.sql("""
                            SELECT count(*) FROM transfers
                             WHERE source_account_id = :src AND state = 'FAILED' AND created_at > :since AND created_at <= :at
                            """)
                    .param("src", source.id()).param("since", Sql.ts(since)).param("at", Sql.ts(at))
                    .query(Long.class).single();
            if (failures >= r.repeatedFailures().maxFailures()) {
                findings.add(new Finding("REPEATED_FAILURES", r.repeatedFailures().severity(), r.repeatedFailures().action(),
                        source.code() + " had " + failures + " failed transfer attempts in the last "
                                + r.repeatedFailures().windowMinutes() + " minutes (threshold "
                                + r.repeatedFailures().maxFailures() + ")."));
            }
        }

        if (r.newCounterparty().enabled() && r.newCounterparty().minAmountMinor().containsKey(currency)) {
            long min = Long.parseLong(r.newCounterparty().minAmountMinor().get(currency));
            if (amountMinor >= min) {
                boolean seen = jdbc.sql("""
                                SELECT EXISTS (SELECT 1 FROM transfers
                                                WHERE source_account_id = :src AND destination_account_id = :dst
                                                  AND state IN ('POSTED', 'REVERSED') AND created_at < :at)
                                """)
                        .param("src", source.id()).param("dst", destination.id()).param("at", Sql.ts(at))
                        .query(Boolean.class).single();
                if (!seen) {
                    findings.add(new Finding("NEW_COUNTERPARTY", r.newCounterparty().severity(), r.newCounterparty().action(),
                            "First transfer from " + source.code() + " to " + destination.code() + " and the amount is at or above "
                                    + Money.format(min, scale) + " " + currency + "."));
                }
            }
        }

        if (findings.isEmpty()) {
            return Assessment.allow(active.version());
        }
        Decision decision = findings.stream().anyMatch(f -> f.action() == RiskRules.Action.BLOCK) ? Decision.BLOCK : Decision.REVIEW;
        RiskRules.Severity severity = findings.stream().map(Finding::severity)
                .max(Comparator.naturalOrder()).orElse(RiskRules.Severity.LOW);
        return new Assessment(decision, severity, List.copyOf(findings), active.version());
    }
}
