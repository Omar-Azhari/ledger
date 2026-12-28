# ADR 0004: Modular monolith with process roles

* Status: accepted
* Date: 2026-12-24

## Decision

One Spring Boot artifact contains packages with clear ownership: identity, accounts, ledger,
transfers, risk, outbox, receipts, reconciliation, audit and overview. Environment flags select
which roles a process runs (`LEDGER_ROLE_API`, `LEDGER_ROLE_RELAY`, `LEDGER_ROLE_CONSUMER`).
Compose runs an `api` container and a `worker` container from the same image.

## Why

* Posting needs one ACID transaction across journal, balances, transfer, outbox and audit.
  Separate services would need distributed transactions or sagas for the core path. This project
  has no reason to pay that cost.
* Running the relay and the consumer in their own process shows the real failure modes, such as a
  broker outage or a worker restart, without a service mesh.
* Module boundaries are package boundaries. Each module owns its tables and SQL, so a module could
  later move out behind its outbox events.

## Consequences

* One deployable and one database. Scaling is vertical, or horizontal for stateless API instances.
  Rate limiting is in memory, so it works for one instance only (see limitations).
* The boundaries are enforced by convention and review, not by the build.
