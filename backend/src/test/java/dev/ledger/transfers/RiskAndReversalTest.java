package dev.ledger.transfers;

import dev.ledger.accounts.AccountService;
import dev.ledger.common.ApiException;
import dev.ledger.risk.RiskRuleRepository;
import dev.ledger.risk.RiskRules;
import dev.ledger.support.Fixtures;
import dev.ledger.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Risk review with real holds, separation of duty, and compensating reversals. */
class RiskAndReversalTest extends IntegrationTest {

    @Autowired
    TransferService transfers;

    @Autowired
    AccountService accounts;

    @Autowired
    RiskRuleRepository rules;

    @Test
    void largeTransferIsHeldThenApprovedAndPosted() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);

        UUID t = fx.transfer(w.operator(), a, b, "USD", 1_500_000).transferId();
        assertThat(fx.state(t)).isEqualTo("PENDING_REVIEW");
        assertThat(fx.posted(a)).isEqualTo(5_000_000);
        assertThat(fx.held(a)).isEqualTo(1_500_000);
        assertThat(fx.available(a)).isEqualTo(3_500_000);
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE transfer_id = ?", t)).isZero();

        UUID caseId = fx.caseFor(t);
        transfers.decide(caseId, TransferService.Decision.APPROVE, "Invoice checked", w.reviewer());

        assertThat(fx.state(t)).isEqualTo("POSTED");
        assertThat(fx.held(a)).isZero();
        assertThat(fx.posted(a)).isEqualTo(3_500_000);
        assertThat(fx.posted(b)).isEqualTo(1_500_000);
        assertThat(fx.count("SELECT count(*) FROM holds WHERE transfer_id = ? AND status = 'CAPTURED'", t)).isEqualTo(1);
        assertThat(fx.count("SELECT count(*) FROM audit_events WHERE target_id = ? AND action = 'risk.approved'", t.toString())).isEqualTo(1);
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void holdReservesFundsAgainstOtherSpending() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 2_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID held = fx.transfer(w.operator(), a, b, "USD", 1_500_000).transferId();
        assertThat(fx.state(held)).isEqualTo("PENDING_REVIEW");

        UUID second = fx.transfer(w.operator(), a, b, "USD", 600_000).transferId();
        assertThat(fx.state(second)).isEqualTo("FAILED");
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE id = ? AND failure_code = 'INSUFFICIENT_FUNDS'", second)).isEqualTo(1);
    }

    @Test
    void creatorCannotDecideOwnTransferAndRejectReleasesHold() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.reviewer(), a, b, "USD", 1_200_000).transferId();
        UUID caseId = fx.caseFor(t);

        assertThatThrownBy(() -> transfers.decide(caseId, TransferService.Decision.APPROVE, null, w.reviewer()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SEPARATION_OF_DUTY"));
        assertThatThrownBy(() -> transfers.decide(caseId, TransferService.Decision.APPROVE, null, w.operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(403));
        assertThatThrownBy(() -> transfers.decide(caseId, TransferService.Decision.REJECT, "no", w.reviewer2()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(400));

        transfers.decide(caseId, TransferService.Decision.REJECT, "Counterparty not verified", w.reviewer2());
        assertThat(fx.state(t)).isEqualTo("REJECTED");
        assertThat(fx.held(a)).isZero();
        assertThat(fx.posted(a)).isEqualTo(5_000_000);
        assertThatThrownBy(() -> transfers.decide(caseId, TransferService.Decision.APPROVE, null, w.reviewer2()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CASE_ALREADY_DECIDED"));
    }

    @Test
    void approvalAfterFreezeFailsSafely() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 1_200_000).transferId();
        accounts.changeStatus(b, AccountService.StatusAction.FREEZE, "Testing freeze during review", w.admin());

        transfers.decide(fx.caseFor(t), TransferService.Decision.APPROVE, "Looks fine", w.reviewer());
        assertThat(fx.state(t)).isEqualTo("FAILED");
        assertThat(fx.held(a)).isZero();
        assertThat(fx.posted(b)).isZero();
    }

    @Test
    void blockRuleRejectsWithoutPosting() {
        RiskRules d = RiskRules.defaults();
        RiskRules blocking = new RiskRules(new RiskRules.LargeAmount(true, Map.of("USD", "100000"), RiskRules.Severity.HIGH,
                RiskRules.Action.BLOCK), d.velocity(), d.repeatedFailures(), d.newCounterparty());
        Fixtures.Ws w = fx.workspace(blocking);
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 200_000).transferId();
        assertThat(fx.state(t)).isEqualTo("REJECTED");
        assertThat(fx.count("SELECT count(*) FROM risk_cases WHERE transfer_id = ? AND status = 'AUTO_REJECTED'", t)).isEqualTo(1);
        assertThat(fx.posted(b)).isZero();
    }

    @Test
    void ruleChangesCreateNewVersionsAndCasesRecordTheVersion() {
        Fixtures.Ws w = fx.workspace();
        RiskRules d = RiskRules.defaults();
        RiskRules lower = new RiskRules(new RiskRules.LargeAmount(true, Map.of("USD", "50000"), RiskRules.Severity.MEDIUM,
                RiskRules.Action.REVIEW), d.velocity(), d.repeatedFailures(), d.newCounterparty());
        int version = rules.insertNext(w.id(), lower, "Lower threshold for test", w.admin().userId(), Instant.now());
        assertThat(version).isEqualTo(2);
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 60_000).transferId();
        assertThat(fx.state(t)).isEqualTo("PENDING_REVIEW");
        assertThat(fx.count("SELECT count(*) FROM risk_cases WHERE transfer_id = ? AND rule_version = 2", t)).isEqualTo(1);
    }

    @Test
    void velocityRuleSendsBurstToReview() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 5_000_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        for (int i = 0; i < 5; i++) {
            assertThat(fx.state(fx.transfer(w.operator(), a, b, "USD", 1_000).transferId())).isEqualTo("POSTED");
        }
        UUID sixth = fx.transfer(w.operator(), a, b, "USD", 1_000).transferId();
        assertThat(fx.state(sixth)).isEqualTo("PENDING_REVIEW");
    }

    @Test
    void reversalMirrorsTheJournalAndCannotRepeat() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 40_000).transferId();

        transfers.reverse(t, "Duplicate instruction", w.reviewer());
        assertThat(fx.state(t)).isEqualTo("REVERSED");
        assertThat(fx.posted(a)).isEqualTo(100_000);
        assertThat(fx.posted(b)).isZero();
        assertThat(fx.count("SELECT count(*) FROM journal_transactions WHERE transfer_id = ? AND kind = 'REVERSAL' AND reverses_journal_id IS NOT NULL", t))
                .isEqualTo(1);
        assertThat(fx.count("""
                SELECT count(*) FROM journal_lines l JOIN journal_transactions j ON j.id = l.journal_id
                 WHERE j.transfer_id = ? AND j.kind = 'REVERSAL' AND ((l.account_id = ? AND l.side = 'DEBIT') OR (l.account_id = ? AND l.side = 'CREDIT'))
                """, t, b, a)).isEqualTo(2);

        assertThatThrownBy(() -> transfers.reverse(t, "Duplicate instruction", w.reviewer()))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("ALREADY_REVERSED");
                    assertThat(e.status().value()).isEqualTo(409);
                });
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    void reversalNeedsFundsAndPostedState() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID c = fx.account(w, "Gamma", "USD", 0);
        UUID t = fx.transfer(w.operator(), a, b, "USD", 40_000).transferId();
        fx.transfer(w.operator(), b, c, "USD", 30_000);

        assertThatThrownBy(() -> transfers.reverse(t, "Customer dispute", w.reviewer()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("REVERSAL_INSUFFICIENT_FUNDS"));
        assertThat(fx.state(t)).isEqualTo("POSTED");

        UUID failed = fx.transfer(w.operator(), c, a, "USD", 999_999).transferId();
        assertThatThrownBy(() -> transfers.reverse(failed, "Not applicable", w.reviewer()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NOT_REVERSIBLE"));
        assertThatThrownBy(() -> transfers.reverse(t, "Customer dispute", w.operator()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status().value()).isEqualTo(403));
    }

    @Test
    void closedAndFrozenAccountsRejectTransfers() {
        Fixtures.Ws w = fx.workspace();
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        UUID empty = fx.account(w, "Empty", "USD", 0);
        accounts.changeStatus(a, AccountService.StatusAction.FREEZE, "Freeze for test", w.admin());
        UUID t = fx.transfer(w.operator(), a, b, "USD", 1_000).transferId();
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE id = ? AND failure_code = 'SOURCE_ACCOUNT_FROZEN'", t)).isEqualTo(1);

        assertThatThrownBy(() -> accounts.changeStatus(a, AccountService.StatusAction.CLOSE, "Close with balance", w.admin()))
                .isInstanceOf(ApiException.class);
        accounts.changeStatus(empty, AccountService.StatusAction.CLOSE, "No longer needed", w.admin());
        accounts.changeStatus(a, AccountService.StatusAction.UNFREEZE, "Unfreeze for test", w.admin());
        UUID toClosed = fx.transfer(w.operator(), a, empty, "USD", 1_000).transferId();
        assertThat(fx.count("SELECT count(*) FROM transfers WHERE id = ? AND failure_code = 'DESTINATION_ACCOUNT_CLOSED'", toClosed)).isEqualTo(1);
        assertThatThrownBy(() -> accounts.changeStatus(empty, AccountService.StatusAction.UNFREEZE, "Reopen", w.admin()))
                .isInstanceOf(ApiException.class);
    }
}
