# Recovery runbook

The procedures assume the local devstack (`scripts\*.ps1`) or Docker Compose (`docker compose …`).
Every screen named here is in the operator UI. Every check named here is also an API endpoint.

## First look

1. **Overview** has a health strip (integrity, event pipeline, review queue, statement exceptions)
   and a "Needs attention" list, most severe first.
2. **Events** shows outbox counts, broker reachability, consumer lag per partition, component
   heartbeats (stale after 2 minutes) and dead letters.
3. **Journal** shows the integrity check: unbalanced journals, projection drift, trial balance.
4. Logs: every line carries a request id (`X-Request-Id`). Error responses return the same id as
   `requestId`. Search the API log for it.

## Broker down

**Symptoms.** Events shows "Broker unreachable" and the "waiting to publish" count rises.
Transfers still post: their events wait in the outbox.

**Do this.**

1. Do not requeue anything. An outage never moves an event to DEAD.
2. Restart the broker. Use `.\scripts\broker.ps1 start`, or `docker compose start broker`.
3. Watch Events. The relay retries with capped backoff and drains the backlog by itself.
   In the recorded demo (`scripts\demo-broker-outage.ps1`), the backlog drained 2 s after the
   broker started.
4. Confirm that "waiting" is 0, the partition lag is 0 and receipts increased.

If it does not drain, check the worker heartbeat (relay). If the heartbeat is stale, restart the
worker (`docker compose restart worker`) or the API process locally. Leased rows become claimable
again after 30 s.

## Dead events (outbox DEAD)

**Cause.** A non-retriable publish error, for example a record that is too large, repeated
`max-attempts` (20) times.

1. Open **Events, Outbox**, filter on DEAD and read `last error`.
2. Fix the cause. Then an admin uses **Requeue** with a reason, which is audited. The event keeps its
   id, so consumers stay idempotent.

## Consumer dead letters

**Cause.** A malformed or unsupported message (not retried), or a transient failure that kept
happening after 3 attempts.

1. Open **Events, Dead letters** and read the error and the payload excerpt.
2. If the original event is fine and the failure was transient (for example the database was
   briefly down), replay the original event from **Events, Outbox** (Replay). The inbox ignores it
   if the first delivery had already succeeded.
3. Malformed test messages ("Send malformed test message", demo mode only) can be left as they
   are. They show that the dead-letter path works.

## BUSY_RETRY (503) on transfers

**Cause.** The balance row lock was not available within 2 s, after 3 retries. This usually means a
long transaction is holding locks on a hot account.

1. The client retries **with the same Idempotency-Key**. Nothing posted twice. Either the original
   attempt committed, and the retry replays it, or nothing committed.
2. Look for long transactions in `pg_stat_activity` (`state = 'idle in transaction'`, old
   `xact_start`). Note that `statement_timeout` (10 s) bounds statements, not idle transactions.

## Integrity check fails

`scripts\verify.ps1` exits with 2. The Journal screen shows a red state. This should be impossible:
the database rejects unbalanced journals, and the projection is updated in the same transaction.
Treat a failure as an incident.

1. **Stop changes.** Stop the API process (or `docker compose stop api worker`) to freeze state.
2. Read the report: which check failed, and the drift samples, which list the account, the
   projected value and the journal value.
3. The journal is the source of truth. A projection can be rebuilt from it:

   ```sql
   -- Inspect first. Expect no rows in a healthy ledger.
   SELECT * FROM ledger_projection_drift;
   ```

   Rebuilding is a manual, reviewed SQL change under change control. No tool for it is shipped,
   on purpose.
4. Never edit `journal_lines`: the triggers refuse it. Correct a wrong posting with a reversal.

## Wrong transfer posted

1. A reviewer opens the transfer and uses **Reverse** with a reason. This posts a compensating
   journal. It can be done once, within 90 days, and only if the destination still has the funds.
2. If the destination has already spent the funds (`REVERSAL_INSUFFICIENT_FUNDS`), arrange a new
   transfer back from the destination's owner. Ledger does not force negative balances.

## Wrong reconciliation match

Matches are audited and the ledger is unchanged. Unmatching is not implemented. To correct a wrong
match, record the problem in the audit trail and re-import a corrected statement. Every new import
is evaluated against transfers that are not yet matched.

## Reset the local sandbox

This deletes all local sandbox data. It works only in demo mode, and only with explicit confirmation.

```powershell
.\scripts\dev-down.ps1
.\scripts\dev-up.ps1 -DbOnly
.\scripts\reset.ps1 -Yes
.\scripts\dev-up.ps1
```

With Compose: `docker compose down -v` deletes the volumes. The next `up` seeds again.
