# Demo script and code tour

## Two-minute demo

Start the stack with `.\scripts\dev-up.ps1` and open http://localhost:5817. Keep a terminal open
for the broker step.

| Time | Do | Point out |
|---|---|---|
| 0:00 | Sign in as **Lena Fischer** (operator) | The sandbox banner. The Overview health strip: integrity balanced, pipeline healthy |
| 0:15 | **Transfers, New transfer**: 2100-0001 to 2100-0003, 125.00 | The preview says what will happen before anything posts: "Will post immediately", balances after |
| 0:30 | Submit, then **Open trace** | One page per transfer: request, risk rules, the balanced journal (debit = credit), events published and consumed |
| 0:45 | New transfer of 10,500.00 | The preview says it will be held. After submit, the available balance drops and the posted balance does not. The hold is real |
| 1:00 | Sign out, sign in as **Ravi Menon** (reviewer). **Risk review**, open the case, approve with a reason | Lena could not have approved her own transfer. The case records the rule version and the reason |
| 1:15 | Terminal: `.\scripts\broker.ps1 stop`. Post another transfer. Open **Events** | The transfer posts anyway. Its event waits in the outbox and the screen says the broker is unreachable |
| 1:30 | `.\scripts\broker.ps1 start` | The backlog drains within seconds. Receipts go up by exactly the events that were waiting |
| 1:40 | **Reconciliation, Import generated sample** | Matched lines, a wrong amount, a duplicate, an unknown reference, and a line with no reference and two candidates that stays open |
| 1:50 | Resolve the ambiguous line with a reason | The match is audited. The ledger never changes from reconciliation |
| 2:00 | **Journal** | The integrity check recomputes everything from the journal: zero unbalanced journals, zero drift |

## Code tour (about five minutes)

A path through the code that explains the main decisions, in reading order.

1. **The schema carries the rules** (`backend/src/main/resources/db/migration`)
   * `V1__core_schema.sql`: money is `bigint` minor units. Composite foreign keys such as
     `(account_id, workspace_id, currency)` make a cross-tenant or cross-currency line impossible.
   * `V2__ledger_invariants.sql`: a deferred constraint trigger proves every journal balances at
     COMMIT, and triggers make the journal and audit log append-only. `DatabaseInvariantsTest`
     checks these with raw SQL, bypassing the application.

2. **The posting path** (`transfers/TransferService.java`, `ledger/BalanceLocks.java`)
   * One READ COMMITTED transaction: an advisory lock on the idempotency key, then the balance rows
     with `FOR UPDATE` in account-id order, then the decision, then journal, projection, transfer,
     outbox row and audit row together.
   * Why pessimistic locks: [ADR 0001](adr/0001-pessimistic-row-locks.md). The benchmark shows zero
     deadlocks with 16 threads moving money in random directions.
   * `common/TransientRetry.java` retries the whole transaction on `40001`, `40P01` and `55P03`,
     then returns `503 BUSY_RETRY`, which is safe to retry with the same key.

3. **Idempotency** (`transfers/RequestHasher.java`, `TransferPostingTest`)
   * The request hash length-prefixes every field, so values cannot shift across boundaries.
   * Same key and body replay the stored result; a changed body is `409`. Twelve parallel requests
     with one key post once.

4. **Risk and holds** (`risk/RiskEngine.java`, `transfers/TransferRepository.java`)
   * Rules are evaluated after the source row is locked, so velocity counts cannot be raced.
   * A held transfer reserves funds. Approval captures the hold; rejection releases it. The
     creator cannot decide their own case.

5. **Events** (`outbox/OutboxRelay.java`, `receipts/ReceiptConsumer.java`)
   * The relay claims rows with `FOR UPDATE SKIP LOCKED` and a lease. A broker outage never moves
     an event to DEAD.
   * The consumer writes the inbox key and the receipt in one transaction, so redelivery is
     harmless. At-least-once delivery, effect once: [ADR 0002](adr/0002-transactional-outbox.md).
   * `OutboxDeliveryTest` stops and restarts a real broker mid-test.

6. **Reconciliation** (`reconciliation/ReconciliationService.java`)
   * Strict parsing with row errors; matching rules in file order; a line without a reference is
     never auto-matched. Manual resolution is audited and needs an equal amount.

7. **The UI** (`web/src`)
   * `lib/money.ts` handles amounts as digit strings with `BigInt`; no floating point anywhere.
   * `pages/TransferDetail.tsx` builds the trace from one API call and polls only while events are in flight. `pages/NewTransfer.tsx` calls the
     preview endpoint as the form changes.
   * `web/e2e/golden.spec.ts` drives the main flows against the real stack.

Questions worth being ready for: what happens if the process dies between the Kafka ack and
marking the row published (the event is sent again and the inbox absorbs it); why not
SERIALIZABLE (wasted work under hot-account contention); how would this scale past one hot account
(split it into sub-accounts or batch its postings).
