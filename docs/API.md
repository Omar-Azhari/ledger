# API

The machine-readable contract is [openapi.json](openapi.json). It was exported from the running
API with `GET /v3/api-docs`. Swagger UI is served at `/swagger-ui.html`. This page covers the
conventions the generated document cannot express well.

## Sessions and CSRF

```
GET  /api/auth/csrf            -> {"token": "..."}  and sets the XSRF-TOKEN cookie
POST /api/auth/login           {"email","password"} with header X-XSRF-TOKEN; sets LEDGER_SESSION
GET  /api/auth/session         -> {user, memberships[{workspaceId, slug, name, baseCurrency, role}], demoMode, csrfToken}
POST /api/auth/logout
GET  /api/auth/demo            -> sandbox user directory (empty unless demo mode; never passwords)
```

Every request that changes state (POST, PUT, PATCH, DELETE) must send `X-XSRF-TOKEN` with the
value of the `XSRF-TOKEN` cookie. The token and the session id rotate at sign-in.

## Workspaces and roles

All business endpoints are under `/api/workspaces/{workspaceId}/…`. The caller must be a member.
Non-members get `404` (not `403`), so workspace ids cannot be probed. Members below the required
role get `403 ROLE_REQUIRED`.

| Action | Minimum role |
|---|---|
| Read anything in the workspace (accounts, transfers, journal, risk queue, events, audit, settings) | VIEWER |
| Create, preview and export transfers. Import statements. Match or dismiss statement lines | OPERATOR |
| Approve or reject risk cases (not your own: `SEPARATION_OF_DUTY`). Reverse transfers | REVIEWER |
| Create, fund, freeze, unfreeze and close accounts. Change risk rules. Requeue or replay events. Send a test poison message (demo mode) | ADMIN |

## Money

Amounts are JSON **strings** of decimal digits in **minor units**: `"amountMinor": "1050"` is
10.50 USD. The currency scale comes from the `currencies` table (JPY has scale 0). A transfer
amount is between 1 and 100,000,000,000 minor units. Transfers are same-currency only.

## Idempotency

`POST /transfers` requires `Idempotency-Key`, and `POST /accounts/{id}/fund` accepts one. A key is 8 to 128 characters from
`[A-Za-z0-9_-]`. The request hash covers every field of the request. Each field is
length-prefixed, so values cannot shift across field boundaries.

| Request | Response |
|---|---|
| New key | `201`, `Idempotent-Replayed: false` |
| Same key, same body | `200`, `Idempotent-Replayed: true`, the original transfer (same id, same state) |
| Same key, different body | `409` `IDEMPOTENCY_KEY_REUSED` |
| Same key sent in parallel | One request posts. The others wait on the advisory lock, then replay |
| Validation failure (`400`/`422`) | The key is not consumed |

A transfer that is refused for a business reason, for example `INSUFFICIENT_FUNDS`, **is** recorded.
It returns `201` with `state: "FAILED"` and the failure code, and a retry with the same key replays
that outcome. Use a new key to try again after adding funds.

## Errors

Errors are [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details:

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "This idempotency key was already used for a different request (SBX-TRF-001201). Generate a new key for a new transfer.",
  "code": "IDEMPOTENCY_KEY_REUSED",
  "requestId": "3b1f…"
}
```

Validation errors add an `errors` array with one entry per field. `code` is stable, so clients can branch on it. `detail` is written for an operator. `requestId`
equals the `X-Request-Id` response header and appears in every log line for that request.

| Status | Codes (selection) |
|---|---|
| 400 | `MALFORMED_JSON`, `CONSTRAINT_VIOLATION`, `INVALID_ID`, `HEADER_INVALID`, `CSV_MALFORMED`, `ENCODING_INVALID`, `FILE_EMPTY`, `TOO_MANY_ROWS` |
| 403 | `ROLE_REQUIRED`, `SEPARATION_OF_DUTY`, `DEMO_ONLY` |
| 404 | `WORKSPACE_NOT_FOUND`, `ACCOUNT_NOT_FOUND`, `TRANSFER_NOT_FOUND`, `RISK_CASE_NOT_FOUND`, `IMPORT_NOT_FOUND`, `LINE_NOT_FOUND`, `EVENT_NOT_FOUND` |
| 409 | `IDEMPOTENCY_KEY_REUSED`, `ALREADY_REVERSED`, `CASE_ALREADY_DECIDED`, `ALREADY_MATCHED`, `IMPORT_DUPLICATE`, `NOTHING_TO_RECONCILE`, `BALANCE_NOT_ZERO`, `PENDING_REVIEW_EXISTS` |
| 422 | `ACCOUNT_NOT_ACTIVE`, `CURRENCY_MISMATCH`, `SAME_ACCOUNT`, `SYSTEM_ACCOUNT`, `NOT_POSTED`, `NOT_REVERSIBLE`, `REVERSAL_WINDOW_EXPIRED`, `REVERSAL_INSUFFICIENT_FUNDS`, `MANUAL_MATCH_AMOUNT_DIFFERS`, `LINE_NOT_OPEN` |
| 429 | `RATE_LIMITED` (with `Retry-After`) |
| 503 | `BUSY_RETRY` (retry with the same idempotency key), `BROKER_UNAVAILABLE` (demo poison message only) |

## Example: create a transfer

```http
POST /api/workspaces/01a2…/transfers
Content-Type: application/json
X-XSRF-TOKEN: 6c0e…
Idempotency-Key: invoice-2026-12-0042

{"sourceAccountId":"…","destinationAccountId":"…","currency":"USD","amountMinor":"125000","memo":"December invoice"}
```

```http
HTTP/1.1 201 Created
Idempotent-Replayed: false

{"id":"…","reference":"SBX-TRF-001243","state":"POSTED","amountMinor":"125000","currency":"USD", …}
```

`POST /transfers/preview` takes the same body and returns the predicted outcome (post, review or
block, with the rule explanations and the balances after) without posting.

## CSV exports

`GET /transfers/export.csv` and `GET /accounts/{id}/entries.csv` stream UTF-8 CSV. Any cell that
starts with `=`, `+`, `-`, `@`, tab or carriage return gets a leading `'`, so a spreadsheet does
not evaluate it as a formula.
