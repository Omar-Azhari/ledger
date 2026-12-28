# Threat model

Scope: the Ledger sandbox as shipped. That means the API, the worker, the web app, PostgreSQL and
Kafka, run locally or with Docker Compose. Ledger holds **synthetic data only** and moves no real
money. No penetration test or external security review has been done. This document records the
design-level analysis and the controls that exist in the code and tests. It is not a certification.

## Assets

1. **Ledger correctness.** Balances, journals and the audit trail. In a real system, losing this is
   losing money.
2. **Tenant separation.** One workspace must never read or change another's data.
3. **Operator accounts and sessions.**
4. **Decision integrity.** Risk approvals, reversals and reconciliation matches must be
   attributable and must follow separation of duty.

## Trust boundaries

```
 browser --(HTTPS in a real deployment; HTTP on localhost)--> nginx/Vite --> API --> PostgreSQL
                                                                  worker --> Kafka (no auth, private network)
```

* The browser is untrusted. Every rule is enforced server-side, and the UI hiding a button is only
  a convenience.
* Uploaded CSV files are untrusted input.
* Kafka messages are treated as untrusted input by the consumer. They are validated, versioned,
  and dead-lettered if malformed.

## Threats and controls (STRIDE)

| Threat | Example | Control in this codebase | Evidence |
|---|---|---|---|
| **Spoofing** | Password guessing | BCrypt (strength 12). 10 sign-in attempts per minute per e-mail and IP, then `429`. Unknown e-mail and wrong password give the same answer and timing | `ApiSecurityTest.repeatedFailedSignInsAreRateLimited` |
| Spoofing | Session fixation | The session id and the CSRF token rotate at sign-in | `ApiSecurityTest.loginRotatesSessionAndRequiresCsrfForMutations` |
| Spoofing | Cross-site request forgery | Double-submit CSRF token (`XSRF-TOKEN` cookie with SameSite=Strict, `X-XSRF-TOKEN` header) on every change. The session cookie is HttpOnly and SameSite=Lax | Same test |
| **Tampering** | Edit or delete a journal line | Append-only triggers on journals and audit. Corrections only by compensating reversal | `DatabaseInvariantsTest.postedJournalLinesCannotBeUpdatedDeletedOrTruncated` |
| Tampering | Replay a transfer request | Idempotency key with a request hash: a replay returns the original result, and a changed body gets `409` | `TransferPostingTest`, `ApiSecurityTest.transferApiReplaysAndConflicts`, E2E |
| Tampering | Race two spends to overdraw | Row locks in a fixed order, the check under the lock, and a DB `CHECK` | `TransferPostingTest.concurrentSpendingNeverOverdraws`, benchmark |
| Tampering | Malicious Kafka message | Schema and version check, then dead letter. No retry for a malformed message | `OutboxDeliveryTest.poisonMessageIsRetriedBoundedThenDeadLettered` |
| **Repudiation** | "I didn't approve that" | Every change writes `audit_events` (actor, role, request id, reason) in the same transaction. Reasons are required for decisions, reversals, status changes and manual matches | `ReconciliationTest.manualMatchIsAuditedAndRequiresEqualAmount` |
| **Information disclosure** | Read another tenant's data | The workspace id is in the path and checked against membership on every request. Every query has a `workspace_id` predicate. Composite foreign keys. Non-members get `404`, not `403` | `ApiSecurityTest.nonMembersSeeNotFoundAndLowRolesSeeForbidden`, `TransferPostingTest.accountsInAnotherWorkspaceAreInvisible`, `ReconciliationTest.importsAreIsolatedByWorkspace`, E2E isolation test |
| Information disclosure | Secrets in logs or audit | `Redactor` masks keys that match password, secret, token, authorization, cookie, api key or session, and also Bearer/Basic values. The access log has no bodies. Errors do not include stack traces | `ApiSecurityTest.auditLogDoesNotStorePasswords` |
| Information disclosure | CSV export opens as a formula in a spreadsheet | The CSV writer prefixes cells that start with `= + - @`, tab or CR with `'` | `ApiSecurityTest.csvExportsNeutraliseFormulaCells`, property test `safeCellNeverStartsWithAFormulaCharacter` |
| Information disclosure | Clickjacking, XSS | CSP (`default-src 'self'`, no inline script), `X-Frame-Options: DENY`, `nosniff`, `Referrer-Policy: no-referrer`. React escapes output. There is no `dangerouslySetInnerHTML` | Headers set in `SecurityConfig` and `web/nginx.conf` |
| **Denial of service** | Huge uploads or bodies | JSON bodies are limited to 64 KiB. CSV uploads are limited to 1 MiB and 5,000 rows. Multipart is limited to 1 MB | `ReconciliationTest.fileLevelProblemsRejectTheWholeImport` |
| Denial of service | Lock pile-up on a hot account | `lock_timeout` 2 s and `statement_timeout` 10 s. Bounded retries, then `503 BUSY_RETRY` | `FailureInjectionTest.lockTimeoutIsRetriedThenReportedAsBusy` |
| Denial of service | Request floods | 240 changes per minute per user (in memory) | Rate limiter in `WebConfig` |
| **Elevation of privilege** | A viewer posts a transfer, or an operator approves a case | Role checks in the service layer: VIEWER < OPERATOR < REVIEWER < ADMIN | `ApiSecurityTest`, E2E viewer test |
| Elevation of privilege | A reviewer approves their own transfer | Separation of duty: the creator cannot decide the case | `RiskAndReversalTest.creatorCannotDecideOwnTransferAndRejectReleasesHold`, E2E |

## Known gaps and accepted risks

* **Demo mode exposes the sandbox user directory.** `GET /api/auth/demo` returns names, e-mails and
  roles (never passwords or hashes) so the sign-in page can list them. It returns an empty list
  unless `LEDGER_DEMO_MODE=true`. Turn demo mode off for any shared environment.
* **The demo password is shared and documented.** All seeded users share `LEDGER_DEMO_PASSWORD`.
  In Compose it must be set in `.env`, and there is no default there. There is no password
  change, MFA or SSO.
* **Rate limiting works for one instance only.** The counters are in memory, so they do not hold
  across several API instances.
* **Kafka runs without TLS or SASL.** It is acceptable only on a private network with synthetic
  data.
* **There is no TLS termination in the repository.** Put HTTPS in front of nginx and set
  `LEDGER_COOKIE_SECURE=true`.
* **The audit log is append-only in the database, but not tamper-evident.** It has no hash chain.
  A database superuser could still change it.
* **No external security review.** No penetration test, dependency scanning beyond `npm audit`, or
  SAST was run.
