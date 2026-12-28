# Testing

Every backend integration test runs against **real PostgreSQL 17.12**, using the embedded binaries
from `io.zonky.test:embedded-postgres`. Each test class gets its own database. The tests use the
same Flyway migrations, triggers and locking as production. The outbox tests use a **real Kafka
broker** started inside the JVM (`TestKafkaBroker`), which they stop and restart. Nothing in the
posting path is mocked.

## Backend (`.\mvnw.cmd -B -pl backend verify`)

| Class | Tests | What it proves |
|---|---|---|
| `TransferPostingTest` | 8 | Replay without a second posting. Key reuse with a different amount is `409`. 12 parallel requests with one key post once. Concurrent spending never overdraws. Two transfers that cannot both succeed leave exactly one. Opposing transfers A→B and B→A in parallel do not deadlock. Validation failures do not consume the key. Accounts in another workspace are invisible |
| `RiskAndReversalTest` | 10 | Large transfer held, then approved and posted. A hold reserves funds against other spending. The creator cannot decide their own case, and rejection releases the hold. Approval after a freeze fails safely. A block rule rejects without posting. Rule changes create versions, and cases record the version. Velocity burst goes to review. Reversal mirrors the journal and cannot repeat. Reversal needs funds and a posted state. Closed and frozen accounts reject transfers |
| `FailureInjectionTest` | 3 | A failure injected after the journal insert rolls everything back: no journal, no projection change, no outbox row. A held lock times out, is retried, then reported as `BUSY_RETRY`. A short lock is absorbed by the retry |
| `DatabaseInvariantsTest` | 6 | Direct SQL that bypasses the application: an unbalanced journal is rejected at COMMIT, a one-line journal is rejected, posted lines cannot be updated, deleted or truncated, projections cannot go negative, transfer terms and terminal states are immutable, and the integrity views are clean after normal activity |
| `OutboxDeliveryTest` | 2 | The broker is stopped while transfers post. Events wait, then publish after a restart, and each effect happens once even with a forced redelivery. A poison message gets bounded retries, then a dead letter |
| `ReconciliationTest` | 5 | Every matching rule classifies its line, and ambiguity stays open. A manual match is audited and needs an equal amount. File-level problems reject the whole import. The sample statement produces the documented exceptions. Imports are isolated by workspace |
| `ApiSecurityTest` | 9 | Through MockMvc with the real security chain: the demo directory never contains passwords, login rotates the session, CSRF is required, non-members get `404` and low roles get `403`, amount, key and currency validation, replay and conflict over HTTP, CSV exports neutralise formulas, failed sign-ins are rate limited, the audit log does not store passwords |
| `MoneyAndCsvProperties` (jqwik) | 8 | Properties: the money format/parse round trip, the valid amount range is accepted exactly, non-digit input is rejected, a safe CSV cell never starts with a formula character, CSV rows parse back to the same cells, the request hash changes when any field changes, hash fields are length-prefixed, and the parser handles quotes, newlines and control characters |
| `DemoSeedTest` | 1 | The seed builds every documented scenario through the real services, and the result passes the integrity check |

**Latest run** (2026-12-24, Windows 11, 8 CPUs, Java 21.0.13): **52 tests, 0 failures, 0 errors,
0 skipped.** `BUILD SUCCESS` in 1 min 30 s.

`LedgerBench` is a benchmark, not a test. Surefire skips it by name, and it runs only when named
explicitly. See [BENCHMARK.md](BENCHMARK.md).

## Web unit tests (`npm test`)

Vitest: `src/lib/money.test.ts` has 5 tests for parsing and formatting minor-unit strings without
floating point. Latest run: 5 passed.

## End-to-end (`npx playwright test --project=chromium`)

The E2E tests run against the real stack: Vite, the API, PostgreSQL and Kafka. Tests that move money
first create and fund **their own accounts** through the API, so the suite can run again and again
against a seeded sandbox.

| Test | Flow |
|---|---|
| sign-in shows a balanced ledger and the sandbox banner | Sign in. The sandbox banner and "Balanced" integrity show |
| post a transfer … then reverse it once | UI drawer: preview "Will post immediately", submit, open the trace, check the balanced journal and "Events delivered" (outbox to Kafka to receipt), reverse with a reason. The API refuses a second reversal (`409`). The source balance is restored |
| same idempotency key replays … conflict | API `201`/`200` replay with the same id/`409`. The trace shows "Replayed 1×". The balance moved once |
| a large transfer is held for review … another reviewer approves | 10,500.00: preview says review, funds held (available drops). The requester sees the separation-of-duty message and no Approve button. A second reviewer approves. The transfer is posted |
| statement import keeps ambiguous lines as exceptions … | Seeds two equal-amount transfers. The operator imports a generated statement. The ambiguous line stays an exception until a manual match with a reason. The reason shows on the Matched tab |
| a viewer sees data but no money-moving controls … | No "New transfer" button. The API `POST` returns `403` |
| a user of another workspace cannot open this one | A Kestrel admin cannot open Aldermoor URLs. The session has no Aldermoor membership. The API returns `403`/`404` |

**Latest runs** (2026-12-24): 7 passed (34.3 s), and again 7 passed (32.6 s). One earlier run had a
flaky reconciliation test. Its cause was a duplicate-statement 409 when no new postings existed.
It was fixed by seeding fresh transfers per run and by making the sample statement cover the most
recent postings.

## Screenshots (`npm run screenshots`)

Playwright captures ten screens at 1440×900, 1280×800, 1024×768 and 390×844 into
`docs/screenshots/`. These are captures of the running application, not mock-ups.

## Static checks

`npm run lint` (ESLint, typescript-eslint, react-hooks) and `npm run typecheck` (`tsc -b`) both
exit 0. `npm audit --omit=dev --audit-level=high` reports 0 vulnerabilities.
`.\scripts\check.ps1` runs all of these, plus the backend verify, the same way CI does.
