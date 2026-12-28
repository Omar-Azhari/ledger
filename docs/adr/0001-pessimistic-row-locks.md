# ADR 0001: Pessimistic row locks in a fixed order for posting

* Status: accepted
* Date: 2026-12-24

## Context

A transfer reads two balances, checks the source has enough available funds, then writes both
balances and a journal. Concurrent transfers that touch the same account must not overdraw it,
lose an update or deadlock. Hot accounts are normal in this domain. One funding account, or one
payer paying many payees, gets most of the traffic.

The options were:

1. **Optimistic concurrency.** Keep a version column on `account_balances`, compare-and-set on
   update, and retry on conflict. The same idea at the isolation level is SERIALIZABLE with
   retries on `40001`.
2. **Pessimistic locks.** `SELECT … FOR UPDATE` on both balance rows inside the transaction,
   always in the same order.
3. **Single writer.** Send every posting for an account through one queue or thread.

## Decision

Use option 2:

* READ COMMITTED transactions.
* `FOR UPDATE` on both `account_balances` rows, in ascending account UUID order (`BalanceLocks.LOCK_ORDER`).
* `lock_timeout` of 2 s.
* A bounded retry (3 attempts, jittered exponential backoff) for `40001`, `40P01` and `55P03`.
  After that the client gets `503 BUSY_RETRY` and can safely retry with the same idempotency key.

Any operation that locks something before the balances (a risk case or transfer row for a
decision or reversal, or the advisory lock on an idempotency key) takes that lock first.
Everything else follows the same balance order.

## Why

* **The hot-account case.** With optimistic concurrency, contention turns into wasted work: every
  loser redoes the risk evaluation and the journal insert. Under a hot account, the retry rate grows
  with the number of writers, and tail latency becomes unbounded unless retries are capped. When
  the cap is hit, the result is failures the user did not cause. Row locks queue the writers instead,
  so each transfer does its work once.
* **Deadlock freedom by construction.** Two transfers A→B and B→A both lock `min(A,B)` first, so
  a lock cycle cannot form. The benchmark runs 16 threads that move money in random directions
  among 4 shared accounts. That run recorded **0** transient retries (no `40P01`, no lock
  timeouts) and **0** `BUSY_RETRY` failures ([BENCHMARK.md](../BENCHMARK.md)).
* **The checks happen under the lock.** The available-balance check, the risk rules that count recent
  transfers per source account (velocity, repeated failures) and the write all run while the row is
  held. Parallel requests cannot all pass a check that only one of them should pass.
  `TransferPostingTest` runs this race against real PostgreSQL: N parallel transfers from an account
  that can pay only some of them.
* **Simple to reason about.** No version columns, and no retry loop around business logic for
  the common case.

## Consequences

* Throughput on one hot account is serialised. On the development machine, 16 threads paying out
  of one account reached about 220 transfers per second. Disjoint pairs reached about 1,000 per second.
  These are local numbers, not a capacity claim. If one account ever needs more, the path forward
  is to split it into sub-accounts, or to batch its postings. Optimistic locking would not help there.
* A slow transaction holding a balance lock delays others on that account. `lock_timeout`
  and `statement_timeout` bound the delay. External calls are never made inside the
  transaction: the broker is reached only through the outbox.
* The 2 s `lock_timeout` and the 3 retries are configuration (`ledger.posting.*`).
