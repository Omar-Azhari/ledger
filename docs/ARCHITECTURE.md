# Architecture

Ledger is a modular monolith. It ships as one Spring Boot artifact. Three process roles are
switched on by environment variables:

| Role | Variable | What it runs |
|---|---|---|
| api | `LEDGER_ROLE_API` | HTTP API (`/api/**`), sessions, all synchronous business logic |
| relay | `LEDGER_ROLE_RELAY` | Outbox relay: claims committed `outbox_events` rows and publishes them to Kafka |
| consumer | `LEDGER_ROLE_CONSUMER` | Kafka listener that turns transfer events into simulated receipts |

Local development runs all three roles in one process. Compose runs `api` (api role only) and
`worker` (relay and consumer) from the same image. The roles share nothing in memory. All
coordination goes through PostgreSQL, so either side can restart on its own.

## Modules

Each module is a Java package under `dev.ledger`. A module owns its tables and SQL.

| Module | Owns | Notes |
|---|---|---|
| `identity` | users, workspaces, memberships | Sessions, CSRF, BCrypt, roles, `/api/auth/*` |
| `accounts` | accounts | Create, fund (balanced opening journal), freeze, unfreeze, close, statements |
| `ledger` | journal_transactions, journal_lines, account_balances, holds | Appends journals, locks and updates projections, integrity check |
| `transfers` | transfers, transfer_attempts | Idempotency, preview, create, decisions, reversals, CSV export |
| `risk` | risk_rule_versions, risk_cases | Versioned rules, evaluation, review queue |
| `outbox` | outbox_events, component_status | Relay, broker probe, events screen, requeue and replay |
| `receipts` | consumer_inbox, receipts, consumer_dead_letters | Deduplicating consumer and dead letters |
| `reconciliation` | statement_imports, statement_lines, statement_row_errors, reconciliation_matches | CSV parsing, matching, manual resolution |
| `audit` | audit_events | Append-only audit log with redaction |
| `overview` | (read-only) | Health strip, daily volume, needs-attention list |
| `demo` | (seed data) | Sandbox workspaces, users, history; `seed`/`reset`/`verify` commands |
| `common` | currencies | Money, CSV writer, errors, retry, request ids, rate limiting |

## Posting a transfer

The posting path is one database transaction at READ COMMITTED. `TransientRetry` wraps it.
The lock order is fixed, so two transfers on the same accounts cannot deadlock:

1. `SET LOCAL lock_timeout` and `statement_timeout`.
2. Take a transaction-scoped advisory lock on `(workspace, idempotency key)`. It serialises
   concurrent requests with the same key.
3. Look up the key. Same request hash: replay the stored result. Different hash: `409`.
4. Lock both `account_balances` rows with `SELECT … FOR UPDATE`, in ascending account id order.
5. Re-read account status and available balance under the lock. Evaluate the risk rules.
6. Then do one of these:
   * **post** the journal and update both projections;
   * **hold** the funds (a hold row plus `held_minor`) and open a risk case;
   * **block** or **fail** with a recorded reason and no ledger effect.
7. In the same transaction, write the transfer state, an outbox event and an audit event.
   COMMIT fires the deferred trigger that proves the journal balances per currency.

```mermaid
sequenceDiagram
    autonumber
    actor Op as Operator (browser)
    participant API as API (TransferService)
    participant DB as PostgreSQL
    participant Relay as Outbox relay
    participant K as Kafka
    participant C as Receipt consumer

    Op->>API: POST /transfers (Idempotency-Key, X-XSRF-TOKEN)
    API->>DB: BEGIN; SET LOCAL lock_timeout
    API->>DB: pg_advisory_xact_lock(hash(workspace, key))
    API->>DB: SELECT transfer by key
    alt key seen, same body
        DB-->>API: stored transfer
        API-->>Op: 200 Idempotent-Replayed: true
    else key seen, different body
        API-->>Op: 409 IDEMPOTENCY_KEY_REUSED
    else new key
        API->>DB: SELECT account_balances … ORDER BY account_id FOR UPDATE
        API->>API: check status, available funds, risk rules
        API->>DB: INSERT journal_transactions and journal_lines (debit = credit)
        API->>DB: UPDATE account_balances (both rows)
        API->>DB: INSERT transfers (POSTED), outbox_events, audit_events
        API->>DB: COMMIT (deferred trigger checks the journal balances)
        API-->>Op: 201 Idempotent-Replayed: false
    end

    loop every 500 ms
        Relay->>DB: claim PENDING rows FOR UPDATE SKIP LOCKED, set lease
        Relay->>K: send (acks=all, idempotent producer, key = transfer id)
        alt broker acknowledged
            Relay->>DB: mark PUBLISHED
        else broker unavailable
            Relay->>DB: keep PENDING, back off (never DEAD for an outage)
        end
    end

    K->>C: record (at-least-once)
    C->>DB: BEGIN; INSERT consumer_inbox (consumer, event_id) ON CONFLICT DO NOTHING
    alt first delivery
        C->>DB: INSERT receipts; COMMIT
    else duplicate
        C->>DB: count duplicate; COMMIT
    end
    C->>K: commit offset
```

## Risk review and holds

If a rule's action is `REVIEW`, the transfer becomes `PENDING_REVIEW`. Its amount is held, so
available balance drops while posted balance does not. A risk case is opened. A reviewer
decides in a second transaction. It locks the case row first, then the balances in the same
account order:

* **Approve** captures the hold and posts the journal. If the source account was frozen or
  closed in the meantime, approval fails and releases the hold.
* **Reject** releases the hold. There is no ledger effect.
* The transfer's creator cannot decide its own case (`SEPARATION_OF_DUTY`). The UI also says why.

## Reversals

A reversal never edits the original journal. It appends a compensating journal with each line's
side swapped. The reversal has a unique key on the original journal, so a transfer can be
reversed once only. It needs a reason, the reviewer role and a posted transfer inside the
90-day window. The destination must still hold the funds, otherwise `REVERSAL_INSUFFICIENT_FUNDS`.

## Events

At-least-once delivery with idempotent effects. This is not exactly-once. The inbox row and the
receipt commit in the same transaction, so a redelivery is harmless. The Events screen shows:

* outbox counts;
* consumer lag per partition (from the Kafka admin API);
* component heartbeats;
* dead letters.

An admin can requeue a `DEAD` event or replay a `PUBLISHED` one. The replay keeps the same event
id, so the consumer ignores it as a duplicate.

## Reconciliation

A statement import is parsed strictly:

* UTF-8, at most 1 MiB and 5,000 rows.
* The header must be exact (`value_date,reference,description,amount,currency`).
* Row errors are stored with their line numbers.

Matching runs in file order. A line with a reference matches only if the transfer is posted and
unmatched, and the currency, amount and date window (±2 days) agree. A line without a reference
is never matched automatically, even when exactly one candidate exists. Exceptions are resolved
by an audited manual match (equal amount and currency) or an audited dismissal. A workspace
advisory lock serialises imports and manual matches. Reconciliation writes only its own tables
and never touches the ledger.

## Frontend

React 19 and TypeScript, built by Vite.

* TanStack Query handles server state. Lists poll while something is in flight.
* React Router holds the workspace slug in the URL.
* The API client adds the CSRF header and parses problem details into readable errors.
* Amounts never pass through floating point. `src/lib/money.ts` formats and parses digit strings.

## Observability

* Every request gets an `X-Request-Id`, which is logged in the access log and returned in errors.
* Each component writes a heartbeat row (`component_status`).
* `/actuator/health` (liveness and readiness) is public. Every other actuator endpoint is denied.
