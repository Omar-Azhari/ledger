# Status

What is built, how each part is checked, and what is deliberately left out. A capability is marked
**done** only when an automated test or a repeatable script exercises it. See
[TESTING.md](TESTING.md) for the suites.

## Core

| Capability | Status | Checked by |
|---|---|---|
| Sign-in, workspace roles, tenant isolation | done | `ApiSecurityTest`, `TransferPostingTest`, `ReconciliationTest`, E2E viewer and isolation tests |
| Accounts: create, fund through a balanced opening journal, freeze, unfreeze, close | done | `RiskAndReversalTest`, `DemoSeedTest`, E2E account setup |
| Idempotent transfers: replay, conflict on a changed body, parallel requests with one key | done | `TransferPostingTest`, `ApiSecurityTest`, E2E |
| Risk rules before posting, review queue, approve and reject | done | `RiskAndReversalTest`, E2E review flow |
| Real holds on transfers under review | done | `RiskAndReversalTest.holdReservesFundsAgainstOtherSpending`, E2E |
| Atomic posting, fixed lock order, no overdraft, no deadlocks | done | `TransferPostingTest`, `FailureInjectionTest`, `DatabaseInvariantsTest`, [benchmark](BENCHMARK.md) |
| Compensating reversals, once only, with a reason | done | `RiskAndReversalTest`, E2E |
| Outbox, Kafka relay, deduplicating consumer, bounded retry, dead letters | done | `OutboxDeliveryTest` |
| Broker outage and recovery | done | `OutboxDeliveryTest`, `scripts/demo-broker-outage.ps1` |
| Reconciliation: strict CSV schema, row errors, exceptions, audited manual match, ledger untouched | done | `ReconciliationTest`, E2E |
| Audit log with redaction, CSV exports safe from formula injection | done | `ApiSecurityTest`, `MoneyAndCsvProperties` |
| Operator UI: Overview, Accounts, Transfers, Journal, Risk review, Reconciliation, Events, Settings | done | E2E, [screenshots](screenshots/) at 1440, 1280, 1024 and 390 px wide |

## Further

| Capability | Status | Checked by |
|---|---|---|
| Versioned risk rules; each case records its rule version | done | `RiskAndReversalTest.ruleChangesCreateNewVersionsAndCasesRecordTheVersion` |
| Separation of duty on risk decisions | done | `RiskAndReversalTest`, E2E |
| Property-based tests for money, CSV and request hashing | done | `MoneyAndCsvProperties` (jqwik) |
| Integrity check as an endpoint, a screen and a command | done | `DatabaseInvariantsTest`, `scripts/verify.ps1` |
| Consumer lag per partition | done | Events screen (manual check) |
| Explicit statement format mapping | done | `ReconciliationTest`, `GET /reconciliation/formats` |

## Packaging

| Item | Status |
|---|---|
| Local stack without Docker (`scripts/dev-up.ps1`) | used for all development and E2E runs |
| Docker Compose (db, broker, api, worker, web) | built, started and smoke-tested by the CI `images` job, including a broker stop and start |
| GitHub Actions CI (backend, web, E2E, images) | all four jobs pass |

## Limitations

| Area | Current state |
|---|---|
| Currencies | Same-currency transfers only. No FX |
| Theme | Light theme only |
| Rate limiting | In memory, so it holds for a single API instance only |
| Outbox | Old `PUBLISHED` rows are not pruned |
| Reconciliation | A manual match cannot be undone; re-import a corrected statement instead |
| Accounts and sign-in | No MFA, SSO or password change. Demo users share one configured password |
| Money movement | None. Every account is synthetic and nothing connects to a bank, by design |
