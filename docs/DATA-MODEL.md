# Data model and invariants

The schema is in `backend/src/main/resources/db/migration`:

* `V1__core_schema.sql` holds the tables and constraints.
* `V2__ledger_invariants.sql` holds the triggers and integrity views.

Flyway applies them on start. `clean` is disabled, except for the explicit `reset` command, which
runs only in demo mode.

## Tables

| Area | Table | Purpose |
|---|---|---|
| Reference | `currencies` | Code and minor-unit scale (USD/EUR/GBP 2, JPY 0) |
| Identity | `users`, `workspaces`, `memberships` | BCrypt password hashes, tenants and per-workspace roles |
| Accounts | `accounts` | Customer (credit-normal) or funding clearing (debit-normal). Status ACTIVE/FROZEN/CLOSED |
| Ledger | `journal_transactions`, `journal_lines` | Append-only double-entry journal. `SBX-JRN-…` references |
| Ledger | `account_balances` | Projection: `posted_minor` on the normal side, `held_minor` = active holds |
| Ledger | `holds` | Funds reserved for a transfer under review: ACTIVE, CAPTURED or RELEASED |
| Transfers | `transfers` | One row per idempotency key. States: PENDING_REVIEW, POSTED, REJECTED, FAILED, REVERSED |
| Transfers | `transfer_attempts` | Every request that reached the key check: created, replayed or conflict |
| Risk | `risk_rule_versions`, `risk_cases` | Versioned rule JSON. A case records the version it was evaluated with |
| Events | `outbox_events` | PENDING, PUBLISHED or DEAD, with attempts, lease and last error |
| Events | `consumer_inbox`, `receipts`, `consumer_dead_letters` | Dedupe keys, the simulated side effect, and failed messages |
| Events | `component_status` | Heartbeats of the relay, the consumer and the broker probe |
| Reconciliation | `statement_imports`, `statement_lines`, `statement_row_errors`, `reconciliation_matches` | Imported files, parsed lines with status and exception code, rejected rows, matches (AUTO or MANUAL) |
| Audit | `audit_events` | Append-only. Actor, action, target, redacted JSON details, request id |

Every tenant-owned table carries `workspace_id`. Foreign keys are **composite**, for example
`(account_id, workspace_id, currency) → accounts`. A journal line, transfer, hold or balance row
therefore cannot point at an account in another workspace or currency. A bug in the application
cannot break this, because the database refuses the row.

## Sign convention

Every account has a normal side:

* Customer accounts are platform liabilities. They are credit-normal.
* The funding clearing account (`1010-<CCY>`) is an asset. It is debit-normal.

`posted_minor` is the balance on the account's normal side:

```
customer balance = credits - debits      funding balance = debits - credits
available        = posted_minor - held_minor
```

Funding an account posts debit `1010-USD` and credit the customer. A transfer from A to B posts
debit A and credit B.

## Invariants and where they are enforced

| # | Invariant | Enforced by |
|---|---|---|
| 1 | Each journal balances per currency (sum of debits = sum of credits) | Deferred constraint trigger `journal_lines_balanced`, checked at COMMIT |
| 2 | A journal has at least two lines | Deferred constraint trigger `journal_transactions_have_lines` |
| 3 | Journal and audit rows are never updated, deleted or truncated | `BEFORE UPDATE/DELETE` and `TRUNCATE` triggers raise an error |
| 4 | Line currency and workspace match the account | Composite foreign keys |
| 5 | No overdraft on non-overdraft accounts (`posted >= 0` and `posted - held >= 0`) | `CHECK account_balances_no_overdraft`, plus the check under row lock in the service |
| 6 | At most one posting journal and one reversal journal per transfer | Partial unique indexes |
| 7 | A transfer's terms (accounts, currency, amount, key, hash) never change. Terminal states are final. Only legal transitions | `transfers_guard_update` trigger. Rows cannot be deleted |
| 8 | An account's currency, type and workspace never change. Closed is final. Accounts are not deleted | `accounts_guard_update` and `accounts_no_delete` triggers |
| 9 | One idempotency key per workspace maps to one transfer | `UNIQUE (workspace_id, idempotency_key)`, plus the advisory lock |
| 10 | Transfer amount is between 1 and 100,000,000,000 minor units, same currency, different accounts | `CHECK` constraints and composite foreign keys |
| 11 | Projection equals the journal, and `held_minor` equals the sum of active holds | View `ledger_projection_drift` (expected: no rows), part of the integrity check |
| 12 | Every POSTED or REVERSED transfer has its journal | Integrity check `orphanPostedTransfers` |

`DatabaseInvariantsTest` runs against real PostgreSQL. It bypasses the application and writes SQL
directly to prove invariants 1, 2, 3, 5 and 7 hold even when the service layer is skipped.

## Integrity check

The `GET /api/workspaces/{id}/integrity` endpoint, the Journal screen, `scripts/verify.ps1` and
the `LEDGER_COMMAND=verify` command all run the same check. It recomputes:

```sql
-- Unbalanced journals (expected: none)
SELECT * FROM ledger_unbalanced_journals;

-- Projection drift (expected: none)
SELECT * FROM ledger_projection_drift;

-- Trial balance per currency: debits must equal credits
SELECT currency,
       sum(amount_minor) FILTER (WHERE side = 'DEBIT')  AS debits,
       sum(amount_minor) FILTER (WHERE side = 'CREDIT') AS credits
  FROM journal_lines GROUP BY currency;

-- Negative balances on accounts that do not allow them (expected: 0)
SELECT count(*) FROM account_balances
 WHERE NOT allow_negative AND (posted_minor < 0 OR posted_minor - held_minor < 0);
```

Example output from the development database, run on 2026-12-24 with `scripts/verify.ps1`:

* 242 journals and 484 lines.
* 0 unbalanced journals and 0 projection drift.
* The trial balance is balanced in EUR, GBP and USD.
* Exit code 0.

## Transfer states

```
            +--> POSTED --(reverse)--> REVERSED
 request ---+--> PENDING_REVIEW --(approve)--> POSTED
            |                    +-(approve, but the account is now frozen or closed)--> FAILED, hold released
            |                    \-(reject)---> REJECTED, hold released
            +--> REJECTED (a BLOCK rule matched; the case is AUTO_REJECTED)
            +--> FAILED   (insufficient funds, frozen or closed account)

FAILED and REJECTED transfers have no ledger effect. Requests that fail validation (bad amount,
unknown account, currency mismatch) are refused with 4xx and do not consume the idempotency key.
```
