# Ledger

[![ci](https://github.com/Omar-Azhari/ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/Omar-Azhari/ledger/actions/workflows/ci.yml)

A sandbox double-entry transaction engine with an operator workbench for risk review,
event tracing and statement reconciliation.

> **Sandbox only.** Every account is synthetic and every amount is simulated. Ledger never
> connects to a bank or card network, never moves real money and makes no regulatory-compliance
> claim. The UI shows this on every screen.

![Overview at 1440×900](docs/screenshots/1440x900-overview.png)

## What it does

* **Double-entry posting.** Every money movement is a journal whose lines balance per currency.
  PostgreSQL enforces this with a deferred constraint trigger, and the journal is append-only.
* **Idempotent transfers.** `POST /transfers` takes an `Idempotency-Key`. The same key and body
  replay the original result. The same key with a different body returns `409 IDEMPOTENCY_KEY_REUSED`.
* **Concurrency-safe.** Balance rows are locked in a fixed order (by account id) inside one
  transaction. Overdraft is impossible, and parallel transfers in random directions do not deadlock.
  The benchmark below measures this.
* **Risk review before posting.** Versioned rules (large amount, velocity, repeated failures,
  new counterparty) can hold a transfer. A held transfer reserves the funds. A different
  reviewer approves it, which posts it, or rejects it, which releases the funds.
* **Compensating reversals.** A posted transfer is never edited. A reviewer reverses it with a new
  journal that mirrors the original, once only, with a reason recorded in the audit log.
* **Transactional outbox and Kafka.** Events commit with the journal. A relay publishes them to Kafka.
  A consumer deduplicates them through an inbox table and writes simulated receipts.
  Poison messages go to a visible dead-letter table. Transfers keep posting while the broker is down.
* **Reconciliation.** Import a clearing-statement CSV with a strict schema. Lines with a reference
  match automatically. Mismatches, duplicates and lines without a reference stay as exceptions
  until an operator matches or dismisses them, with a reason. Reconciliation never changes the ledger.
* **Operator UI.** Overview, Accounts, Transfers (with a full trace per transfer), Journal, Risk
  review, Reconciliation, Events and Settings (members, roles, audit log). It works from
  1440 px wide down to 390 px.

## Quick start (no Docker needed)

Requirements: Java 21 and Node 24. Maven is not needed, because the wrapper is in the repository.
PostgreSQL 17 and Kafka 4.4 run as local Java processes. They use the real binaries and keep their
data in `.devdata/`.

```powershell
.\scripts\dev-up.ps1 -Build
```

Open http://localhost:5817 and pick a sandbox user on the sign-in page. Unless
`LEDGER_DEMO_PASSWORD` was set before the first start, every seeded user's password is
`sandbox-demo-2026`.

| User | Aldermoor Sandbox (USD) | Kestrel Labs Sandbox (EUR) |
|---|---|---|
| ada.okafor@aldermoor.test | Admin | Viewer |
| ravi.menon@aldermoor.test | Reviewer | |
| lena.fischer@aldermoor.test | Operator | |
| sam.ortiz@aldermoor.test | Viewer | |
| mira.kowalski@kestrel.test | | Admin |

Stop everything with `.\scripts\dev-down.ps1`. Other scripts:

| Script | What it does |
|---|---|
| `scripts\broker.ps1 stop\|start\|status` | Stops or starts the broker to show an outage |
| `scripts\demo-broker-outage.ps1` | Stops the broker, posts a transfer, starts the broker and shows the backlog drain |
| `scripts\verify.ps1` | Runs the ledger integrity check (exit code 0 means every invariant holds) |
| `scripts\seed.ps1` / `scripts\reset.ps1 -Yes` | Seeds an empty database, or deletes the local sandbox data and seeds it again |
| `scripts\bench.ps1` | Runs the concurrency benchmark |
| `scripts\check.ps1 [-E2E]` | Runs the same checks as CI |
| `scripts\smoke.ps1` | Signs in and calls the main read endpoints |

### With Docker Compose

```bash
cp .env.example .env    # set POSTGRES_PASSWORD and LEDGER_DEMO_PASSWORD
docker compose up --build -d
# open http://localhost:8090
```

Compose runs `db` (PostgreSQL 17), `broker` (Kafka 4.4, KRaft), `api`, `worker` (outbox relay
and consumer, same image) and `web` (nginx serving the SPA and proxying `/api`). Only the web
port is published, on 127.0.0.1. The CI workflow builds the images and starts the stack; it has
not been run on a local Docker install.

## Architecture

```
            +-------------------- one Spring Boot artifact, roles by env --------------------+
 browser -- | nginx/Vite -> api: identity . accounts . transfers . risk . reconciliation      |
            |                    ledger (journal, balances) . audit . outbox (table)         |
            |             worker: outbox relay -> Kafka -> receipt consumer (inbox dedupe)    |
            +---------------------------------------------------------------------------------+
                                     PostgreSQL 17            Kafka 4.4
```

A modular monolith in Java 21 and Spring Boot 4.2. It uses explicit SQL through `JdbcClient`,
with no ORM in the posting path. Flyway manages migrations. The frontend is React 19 with
TypeScript and TanStack Query. More detail:

* [Architecture and posting sequence](docs/ARCHITECTURE.md)
* [Data model and invariants](docs/DATA-MODEL.md)
* ADRs: [pessimistic locking](docs/adr/0001-pessimistic-row-locks.md), [outbox](docs/adr/0002-transactional-outbox.md), [minor units](docs/adr/0003-integer-minor-units.md), [modular monolith](docs/adr/0004-modular-monolith.md)
* [API](docs/API.md) and [OpenAPI document](docs/openapi.json). Swagger UI is at `/swagger-ui.html`.
* [Threat model](docs/THREAT-MODEL.md), [recovery runbook](docs/RUNBOOK.md), [deployment](docs/DEPLOYMENT.md)
* [Testing](docs/TESTING.md), [benchmark](docs/BENCHMARK.md), [status and limitations](docs/STATUS.md)
* [Demo script and code tour](docs/DEMO.md)

## Testing

```powershell
.\mvnw.cmd -B -pl backend verify              # JUnit + jqwik against real PostgreSQL 17 and an in-JVM Kafka
cd web; npm run lint; npm run typecheck; npm test; npm run build
npx playwright test --project=chromium        # needs .\scripts\dev-up.ps1 first
```

[docs/TESTING.md](docs/TESTING.md) lists what each suite covers and the latest results.

## Benchmark

`.\scripts\bench.ps1` posts 2,000 transfers in each of three contention patterns, using 16
threads, against an embedded PostgreSQL 17. It then runs the integrity check. The latest
measured numbers and the machine they came from are in [docs/BENCHMARK.md](docs/BENCHMARK.md).
They are local measurements, not a capacity claim.

## Limitations

The full list is in [docs/STATUS.md](docs/STATUS.md#limitations):

* Same-currency transfers only. There is no FX.
* Light theme only.
* Rate limiting is in memory and works for one instance only.
* The Compose stack is exercised in CI only.

## Screenshots

Real captures from the running app at 1440×900, 1280×800, 1024×768 and 390×844 are in
[docs/screenshots/](docs/screenshots/). `npm run screenshots` regenerates them.

| Transfer trace | Risk review | Reconciliation | Mobile |
|---|---|---|---|
| ![](docs/screenshots/1280x800-transfer-trace.png) | ![](docs/screenshots/1280x800-risk.png) | ![](docs/screenshots/1280x800-reconciliation.png) | ![](docs/screenshots/390x844-overview.png) |
