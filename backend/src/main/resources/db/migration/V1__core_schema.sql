-- Ledger core schema.
--
-- Conventions
--   * Money is BIGINT minor units of the row's currency. Never floating point.
--   * Every tenant-owned row carries workspace_id. Composite foreign keys pin related rows to the
--     same workspace and, where relevant, the same currency, so a cross-tenant or cross-currency
--     reference is rejected by the database even if application code is wrong.
--   * Timestamps are timestamptz and are written by the server (UTC).
--   * Journal and audit tables are append-only (see triggers in V2).

CREATE TABLE currencies (
    code  char(3)  PRIMARY KEY CHECK (code ~ '^[A-Z]{3}$'),
    scale smallint NOT NULL CHECK (scale BETWEEN 0 AND 4),
    name  text     NOT NULL
);

INSERT INTO currencies (code, scale, name) VALUES
    ('USD', 2, 'US dollar'),
    ('EUR', 2, 'Euro'),
    ('GBP', 2, 'Pound sterling'),
    ('JPY', 0, 'Japanese yen');

CREATE TABLE users (
    id            uuid        PRIMARY KEY,
    email         text        NOT NULL UNIQUE CHECK (email = lower(email) AND char_length(email) <= 254),
    display_name  text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
    password_hash text        NOT NULL,
    disabled      boolean     NOT NULL DEFAULT false,
    created_at    timestamptz NOT NULL
);

CREATE TABLE workspaces (
    id            uuid        PRIMARY KEY,
    slug          text        NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{3,40}$'),
    name          text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 80),
    base_currency char(3)     NOT NULL REFERENCES currencies (code),
    -- This system only ever hosts sandboxes. The column exists so the rule is explicit.
    sandbox       boolean     NOT NULL DEFAULT true CHECK (sandbox),
    created_at    timestamptz NOT NULL
);

CREATE TABLE memberships (
    workspace_id uuid        NOT NULL REFERENCES workspaces (id),
    user_id      uuid        NOT NULL REFERENCES users (id),
    role         text        NOT NULL CHECK (role IN ('VIEWER', 'OPERATOR', 'REVIEWER', 'ADMIN')),
    created_at   timestamptz NOT NULL,
    PRIMARY KEY (workspace_id, user_id)
);
CREATE INDEX memberships_user_idx ON memberships (user_id);

-- Account types and their normal side:
--   CUSTOMER  platform liability (credit-normal). Displayed balance = credits - debits.
--   FUNDING   simulated funding clearing asset (debit-normal). Source of opening balances.
CREATE TABLE accounts (
    id                uuid        PRIMARY KEY,
    workspace_id      uuid        NOT NULL REFERENCES workspaces (id),
    code              text        NOT NULL CHECK (code ~ '^[0-9]{4}-[A-Z0-9]{3,6}$'),
    name              text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 80),
    type              text        NOT NULL CHECK (type IN ('CUSTOMER', 'FUNDING')),
    normal_side       text        NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    currency          char(3)     NOT NULL REFERENCES currencies (code),
    status            text        NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    allow_negative    boolean     NOT NULL DEFAULT false,
    system_account    boolean     NOT NULL DEFAULT false,
    status_reason     text        NULL CHECK (char_length(status_reason) <= 200),
    status_changed_at timestamptz NULL,
    created_by        uuid        NULL REFERENCES users (id),
    created_at        timestamptz NOT NULL,
    UNIQUE (workspace_id, code),
    UNIQUE (id, workspace_id),
    UNIQUE (id, workspace_id, currency),
    CHECK ((type = 'CUSTOMER' AND normal_side = 'CREDIT') OR (type = 'FUNDING' AND normal_side = 'DEBIT'))
);
-- One funding clearing account per workspace and currency.
CREATE UNIQUE INDEX accounts_one_funding_per_currency ON accounts (workspace_id, currency) WHERE type = 'FUNDING';
CREATE INDEX accounts_workspace_idx ON accounts (workspace_id, status);

-- Balance projection, maintained in the same transaction as journal inserts.
-- posted_minor is on the account's normal side. held_minor is the sum of ACTIVE holds.
CREATE TABLE account_balances (
    account_id     uuid        PRIMARY KEY,
    workspace_id   uuid        NOT NULL,
    currency       char(3)     NOT NULL,
    posted_minor   bigint      NOT NULL DEFAULT 0,
    held_minor     bigint      NOT NULL DEFAULT 0 CHECK (held_minor >= 0),
    allow_negative boolean     NOT NULL,
    version        bigint      NOT NULL DEFAULT 0,
    updated_at     timestamptz NOT NULL,
    FOREIGN KEY (account_id, workspace_id, currency) REFERENCES accounts (id, workspace_id, currency),
    CONSTRAINT account_balances_no_overdraft CHECK (allow_negative OR (posted_minor >= 0 AND posted_minor - held_minor >= 0))
);

CREATE SEQUENCE transfer_reference_seq START 1000;
CREATE SEQUENCE journal_reference_seq START 5000;
CREATE SEQUENCE account_code_seq START 1;

-- kind FUNDING: simulated opening balance, source is the FUNDING account, ADMIN only.
-- kind TRANSFER: customer to customer, same currency.
CREATE TABLE transfers (
    id                     uuid        PRIMARY KEY,
    workspace_id           uuid        NOT NULL REFERENCES workspaces (id),
    reference              text        NOT NULL UNIQUE CHECK (reference ~ '^SBX-(TRF|FND)-[0-9]{6,}$'),
    kind                   text        NOT NULL CHECK (kind IN ('TRANSFER', 'FUNDING')),
    source_account_id      uuid        NOT NULL,
    destination_account_id uuid        NOT NULL,
    currency               char(3)     NOT NULL,
    amount_minor           bigint      NOT NULL CHECK (amount_minor > 0 AND amount_minor <= 100000000000),
    memo                   text        NULL CHECK (char_length(memo) <= 140),
    external_reference     text        NULL CHECK (external_reference ~ '^[A-Za-z0-9._/-]{1,40}$'),
    state                  text        NOT NULL CHECK (state IN ('PENDING_REVIEW', 'POSTED', 'REJECTED', 'FAILED', 'REVERSED')),
    failure_code           text        NULL,
    failure_detail         text        NULL CHECK (char_length(failure_detail) <= 300),
    idempotency_key        text        NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{8,128}$'),
    request_hash           char(64)    NOT NULL,
    created_by             uuid        NOT NULL REFERENCES users (id),
    created_at             timestamptz NOT NULL,
    updated_at             timestamptz NOT NULL,
    posted_at              timestamptz NULL,
    reversed_at            timestamptz NULL,
    UNIQUE (workspace_id, idempotency_key),
    UNIQUE (id, workspace_id),
    CHECK (source_account_id <> destination_account_id),
    CHECK ((state IN ('FAILED', 'REJECTED')) = (failure_code IS NOT NULL)),
    CHECK ((state IN ('POSTED', 'REVERSED')) = (posted_at IS NOT NULL)),
    CHECK ((state = 'REVERSED') = (reversed_at IS NOT NULL)),
    FOREIGN KEY (source_account_id, workspace_id, currency) REFERENCES accounts (id, workspace_id, currency),
    FOREIGN KEY (destination_account_id, workspace_id, currency) REFERENCES accounts (id, workspace_id, currency)
);
CREATE INDEX transfers_workspace_created_idx ON transfers (workspace_id, created_at DESC);
CREATE INDEX transfers_source_created_idx ON transfers (source_account_id, created_at DESC);
CREATE INDEX transfers_destination_created_idx ON transfers (destination_account_id, created_at DESC);
CREATE INDEX transfers_state_idx ON transfers (workspace_id, state);

-- Every request that reached the idempotency check, including replays and conflicts.
CREATE TABLE transfer_attempts (
    id              bigserial   PRIMARY KEY,
    workspace_id    uuid        NOT NULL REFERENCES workspaces (id),
    idempotency_key text        NOT NULL,
    request_hash    char(64)    NOT NULL,
    transfer_id     uuid        NULL,
    outcome         text        NOT NULL CHECK (outcome IN ('CREATED', 'REPLAYED', 'CONFLICT')),
    actor_user_id   uuid        NOT NULL REFERENCES users (id),
    request_id      text        NULL,
    received_at     timestamptz NOT NULL,
    FOREIGN KEY (transfer_id, workspace_id) REFERENCES transfers (id, workspace_id)
);
CREATE INDEX transfer_attempts_transfer_idx ON transfer_attempts (transfer_id);
CREATE INDEX transfer_attempts_key_idx ON transfer_attempts (workspace_id, idempotency_key);

-- Funds reserved while a transfer waits for risk review.
CREATE TABLE holds (
    id           uuid        PRIMARY KEY,
    workspace_id uuid        NOT NULL,
    transfer_id  uuid        NOT NULL UNIQUE,
    account_id   uuid        NOT NULL,
    currency     char(3)     NOT NULL,
    amount_minor bigint      NOT NULL CHECK (amount_minor > 0),
    status       text        NOT NULL CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED')),
    created_at   timestamptz NOT NULL,
    resolved_at  timestamptz NULL,
    CHECK ((status = 'ACTIVE') = (resolved_at IS NULL)),
    FOREIGN KEY (transfer_id, workspace_id) REFERENCES transfers (id, workspace_id),
    FOREIGN KEY (account_id, workspace_id, currency) REFERENCES accounts (id, workspace_id, currency)
);
CREATE INDEX holds_active_account_idx ON holds (account_id) WHERE status = 'ACTIVE';

CREATE TABLE journal_transactions (
    id                  uuid        PRIMARY KEY,
    workspace_id        uuid        NOT NULL REFERENCES workspaces (id),
    reference           text        NOT NULL UNIQUE CHECK (reference ~ '^SBX-JRN-[0-9]{6,}$'),
    kind                text        NOT NULL CHECK (kind IN ('FUNDING', 'TRANSFER', 'REVERSAL')),
    transfer_id         uuid        NOT NULL,
    reverses_journal_id uuid        NULL UNIQUE REFERENCES journal_transactions (id),
    description         text        NOT NULL CHECK (char_length(description) <= 200),
    posted_at           timestamptz NOT NULL,
    created_by          uuid        NULL REFERENCES users (id),
    UNIQUE (id, workspace_id),
    CHECK ((kind = 'REVERSAL') = (reverses_journal_id IS NOT NULL)),
    FOREIGN KEY (transfer_id, workspace_id) REFERENCES transfers (id, workspace_id)
);
-- At most one posting journal and one reversal journal per transfer.
CREATE UNIQUE INDEX journal_one_posting_per_transfer ON journal_transactions (transfer_id) WHERE kind IN ('FUNDING', 'TRANSFER');
CREATE UNIQUE INDEX journal_one_reversal_per_transfer ON journal_transactions (transfer_id) WHERE kind = 'REVERSAL';
CREATE INDEX journal_workspace_posted_idx ON journal_transactions (workspace_id, posted_at DESC);

CREATE TABLE journal_lines (
    id           uuid     PRIMARY KEY,
    journal_id   uuid     NOT NULL,
    workspace_id uuid     NOT NULL,
    line_no      smallint NOT NULL CHECK (line_no > 0),
    account_id   uuid     NOT NULL,
    currency     char(3)  NOT NULL,
    side         text     NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount_minor bigint   NOT NULL CHECK (amount_minor > 0),
    UNIQUE (journal_id, line_no),
    FOREIGN KEY (journal_id, workspace_id) REFERENCES journal_transactions (id, workspace_id),
    FOREIGN KEY (account_id, workspace_id, currency) REFERENCES accounts (id, workspace_id, currency)
);
CREATE INDEX journal_lines_account_idx ON journal_lines (account_id, journal_id);
CREATE INDEX journal_lines_journal_idx ON journal_lines (journal_id);

-- Risk rules are versioned per workspace. The highest version is active.
CREATE TABLE risk_rule_versions (
    workspace_id uuid        NOT NULL REFERENCES workspaces (id),
    version      integer     NOT NULL CHECK (version > 0),
    rules        jsonb       NOT NULL,
    comment      text        NOT NULL CHECK (char_length(comment) BETWEEN 1 AND 200),
    created_by   uuid        NULL REFERENCES users (id),
    created_at   timestamptz NOT NULL,
    PRIMARY KEY (workspace_id, version)
);

CREATE TABLE risk_cases (
    id              uuid        PRIMARY KEY,
    workspace_id    uuid        NOT NULL,
    transfer_id     uuid        NOT NULL UNIQUE,
    status          text        NOT NULL CHECK (status IN ('OPEN', 'APPROVED', 'REJECTED', 'AUTO_REJECTED')),
    severity        text        NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH')),
    rule_version    integer     NOT NULL,
    findings        jsonb       NOT NULL,
    created_at      timestamptz NOT NULL,
    decided_by      uuid        NULL REFERENCES users (id),
    decided_at      timestamptz NULL,
    decision_reason text        NULL CHECK (char_length(decision_reason) <= 300),
    outcome_detail  text        NULL CHECK (char_length(outcome_detail) <= 300),
    CHECK ((status = 'OPEN') = (decided_at IS NULL)),
    FOREIGN KEY (transfer_id, workspace_id) REFERENCES transfers (id, workspace_id),
    FOREIGN KEY (workspace_id, rule_version) REFERENCES risk_rule_versions (workspace_id, version)
);
CREATE INDEX risk_cases_open_idx ON risk_cases (workspace_id, status, created_at);

-- Transactional outbox. Rows are written in the same transaction as the state change.
CREATE TABLE outbox_events (
    id              uuid        PRIMARY KEY,
    workspace_id    uuid        NOT NULL REFERENCES workspaces (id),
    aggregate_type  text        NOT NULL,
    aggregate_id    uuid        NOT NULL,
    event_type      text        NOT NULL,
    event_version   smallint    NOT NULL DEFAULT 1,
    payload         jsonb       NOT NULL,
    status          text        NOT NULL CHECK (status IN ('PENDING', 'PUBLISHED', 'DEAD')),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    publish_count   integer     NOT NULL DEFAULT 0 CHECK (publish_count >= 0),
    next_attempt_at timestamptz NOT NULL,
    lease_until     timestamptz NULL,
    last_error      text        NULL CHECK (char_length(last_error) <= 500),
    created_at      timestamptz NOT NULL,
    published_at    timestamptz NULL
);
CREATE INDEX outbox_pending_idx ON outbox_events (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX outbox_workspace_idx ON outbox_events (workspace_id, created_at DESC);
CREATE INDEX outbox_aggregate_idx ON outbox_events (aggregate_id);

-- Consumer inbox: one row per (consumer, event). The insert and the side effect share a
-- transaction, which makes redelivery harmless.
CREATE TABLE consumer_inbox (
    consumer           text        NOT NULL,
    event_id           uuid        NOT NULL,
    workspace_id       uuid        NOT NULL,
    event_type         text        NOT NULL,
    first_processed_at timestamptz NOT NULL,
    last_seen_at       timestamptz NOT NULL,
    duplicate_count    integer     NOT NULL DEFAULT 0,
    PRIMARY KEY (consumer, event_id)
);
CREATE INDEX consumer_inbox_workspace_idx ON consumer_inbox (workspace_id, first_processed_at DESC);

-- Simulated side effect: an account advice ("receipt") per affected customer account.
CREATE TABLE receipts (
    id           uuid        PRIMARY KEY,
    workspace_id uuid        NOT NULL,
    event_id     uuid        NOT NULL,
    transfer_id  uuid        NOT NULL,
    account_id   uuid        NOT NULL,
    kind         text        NOT NULL CHECK (kind IN ('DEBIT_ADVICE', 'CREDIT_ADVICE')),
    amount_minor bigint      NOT NULL CHECK (amount_minor > 0),
    currency     char(3)     NOT NULL,
    body         text        NOT NULL,
    created_at   timestamptz NOT NULL,
    UNIQUE (event_id, account_id)
);
CREATE INDEX receipts_workspace_idx ON receipts (workspace_id, created_at DESC);

CREATE TABLE consumer_dead_letters (
    id              bigserial   PRIMARY KEY,
    consumer        text        NOT NULL,
    workspace_id    uuid        NULL,
    event_id        uuid        NULL,
    topic           text        NOT NULL,
    kafka_partition integer     NOT NULL,
    kafka_offset    bigint      NOT NULL,
    error           text        NOT NULL CHECK (char_length(error) <= 500),
    payload_excerpt text        NULL CHECK (char_length(payload_excerpt) <= 1000),
    created_at      timestamptz NOT NULL
);

-- Liveness of background components (relay, consumer), readable by the API process.
CREATE TABLE component_status (
    component  text        PRIMARY KEY,
    instance   text        NOT NULL,
    healthy    boolean     NOT NULL,
    detail     text        NULL CHECK (char_length(detail) <= 500),
    updated_at timestamptz NOT NULL
);

CREATE TABLE statement_imports (
    id           uuid        PRIMARY KEY,
    workspace_id uuid        NOT NULL REFERENCES workspaces (id),
    format       text        NOT NULL,
    source_label text        NOT NULL CHECK (char_length(source_label) <= 80),
    file_name    text        NOT NULL CHECK (char_length(file_name) <= 120),
    file_sha256  char(64)    NOT NULL,
    row_count    integer     NOT NULL CHECK (row_count >= 0),
    error_count  integer     NOT NULL CHECK (error_count >= 0),
    period_start date        NULL,
    period_end   date        NULL,
    imported_by  uuid        NOT NULL REFERENCES users (id),
    created_at   timestamptz NOT NULL,
    UNIQUE (workspace_id, file_sha256),
    UNIQUE (id, workspace_id)
);

CREATE TABLE statement_lines (
    id               uuid        PRIMARY KEY,
    import_id        uuid        NOT NULL,
    workspace_id     uuid        NOT NULL,
    line_no          integer     NOT NULL CHECK (line_no > 0),
    value_date       date        NOT NULL,
    reference        text        NULL,
    description      text        NOT NULL,
    currency         char(3)     NOT NULL REFERENCES currencies (code),
    amount_minor     bigint      NOT NULL CHECK (amount_minor > 0),
    status           text        NOT NULL CHECK (status IN ('MATCHED', 'EXCEPTION', 'DISMISSED')),
    exception_code   text        NULL,
    exception_detail text        NULL CHECK (char_length(exception_detail) <= 300),
    candidates       jsonb       NULL,
    resolved_by      uuid        NULL REFERENCES users (id),
    resolved_at      timestamptz NULL,
    resolution_note  text        NULL CHECK (char_length(resolution_note) <= 300),
    UNIQUE (import_id, line_no),
    UNIQUE (id, workspace_id),
    FOREIGN KEY (import_id, workspace_id) REFERENCES statement_imports (id, workspace_id)
);
CREATE INDEX statement_lines_status_idx ON statement_lines (workspace_id, status);
CREATE INDEX statement_lines_reference_idx ON statement_lines (workspace_id, reference);

CREATE TABLE statement_row_errors (
    id        bigserial PRIMARY KEY,
    import_id uuid      NOT NULL REFERENCES statement_imports (id),
    line_no   integer   NOT NULL,
    field     text      NULL,
    message   text      NOT NULL CHECK (char_length(message) <= 200)
);

-- One statement line matches at most one transfer and vice versa.
CREATE TABLE reconciliation_matches (
    id                uuid        PRIMARY KEY,
    workspace_id      uuid        NOT NULL,
    statement_line_id uuid        NOT NULL UNIQUE,
    transfer_id       uuid        NOT NULL UNIQUE,
    method            text        NOT NULL CHECK (method IN ('AUTO', 'MANUAL')),
    matched_by        uuid        NULL REFERENCES users (id),
    reason            text        NULL CHECK (char_length(reason) <= 300),
    created_at        timestamptz NOT NULL,
    CHECK (method = 'AUTO' OR (matched_by IS NOT NULL AND reason IS NOT NULL)),
    FOREIGN KEY (statement_line_id, workspace_id) REFERENCES statement_lines (id, workspace_id),
    FOREIGN KEY (transfer_id, workspace_id) REFERENCES transfers (id, workspace_id)
);

CREATE TABLE audit_events (
    id            bigserial   PRIMARY KEY,
    workspace_id  uuid        NULL REFERENCES workspaces (id),
    actor_user_id uuid        NULL REFERENCES users (id),
    actor_label   text        NOT NULL,
    action        text        NOT NULL,
    target_type   text        NOT NULL,
    target_id     text        NULL,
    request_id    text        NULL,
    details       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at    timestamptz NOT NULL
);
CREATE INDEX audit_workspace_idx ON audit_events (workspace_id, created_at DESC);
CREATE INDEX audit_target_idx ON audit_events (target_type, target_id);
