-- Database-enforced ledger invariants. Application code checks the same rules first and returns
-- friendly errors; these triggers are the last line of defence if that code is wrong.

-- 1. Append-only tables -----------------------------------------------------------------------

CREATE FUNCTION ledger_forbid_mutation() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'ledger_append_only: % on % is not allowed; post a compensating entry instead', TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'P0001';
END;
$$;

CREATE TRIGGER journal_transactions_append_only
    BEFORE UPDATE OR DELETE ON journal_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();
CREATE TRIGGER journal_transactions_no_truncate
    BEFORE TRUNCATE ON journal_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_mutation();

CREATE TRIGGER journal_lines_append_only
    BEFORE UPDATE OR DELETE ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();
CREATE TRIGGER journal_lines_no_truncate
    BEFORE TRUNCATE ON journal_lines
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_mutation();

CREATE TRIGGER audit_events_append_only
    BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();
CREATE TRIGGER audit_events_no_truncate
    BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_mutation();

-- 2. Every journal balances per currency and has at least two lines ---------------------------
-- Constraint triggers are deferred to commit, so lines can be inserted one at a time.

CREATE FUNCTION ledger_assert_journal_balanced(p_journal_id uuid) RETURNS void
    LANGUAGE plpgsql AS
$$
DECLARE
    v_lines   integer;
    v_bad     record;
BEGIN
    SELECT count(*) INTO v_lines FROM journal_lines WHERE journal_id = p_journal_id;
    IF v_lines < 2 THEN
        RAISE EXCEPTION 'ledger_unbalanced: journal % has % line(s), at least 2 required', p_journal_id, v_lines
            USING ERRCODE = '23514';
    END IF;

    SELECT currency,
           sum(amount_minor) FILTER (WHERE side = 'DEBIT')  AS debits,
           sum(amount_minor) FILTER (WHERE side = 'CREDIT') AS credits
      INTO v_bad
      FROM journal_lines
     WHERE journal_id = p_journal_id
     GROUP BY currency
    HAVING coalesce(sum(amount_minor) FILTER (WHERE side = 'DEBIT'), 0)
        <> coalesce(sum(amount_minor) FILTER (WHERE side = 'CREDIT'), 0)
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'ledger_unbalanced: journal % in % has debits % and credits %',
            p_journal_id, v_bad.currency, coalesce(v_bad.debits, 0), coalesce(v_bad.credits, 0)
            USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE FUNCTION ledger_check_journal_from_line() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ledger_assert_journal_balanced(NEW.journal_id);
    RETURN NULL;
END;
$$;

CREATE FUNCTION ledger_check_journal_from_header() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ledger_assert_journal_balanced(NEW.id);
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_lines_balanced
    AFTER INSERT ON journal_lines
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_journal_from_line();

CREATE CONSTRAINT TRIGGER journal_transactions_have_lines
    AFTER INSERT ON journal_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_journal_from_header();

-- 3. Transfer state machine and immutable transfer terms --------------------------------------

CREATE FUNCTION ledger_guard_transfer_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.workspace_id <> OLD.workspace_id
        OR NEW.reference <> OLD.reference
        OR NEW.kind <> OLD.kind
        OR NEW.source_account_id <> OLD.source_account_id
        OR NEW.destination_account_id <> OLD.destination_account_id
        OR NEW.currency <> OLD.currency
        OR NEW.amount_minor <> OLD.amount_minor
        OR NEW.idempotency_key <> OLD.idempotency_key
        OR NEW.request_hash <> OLD.request_hash
        OR NEW.created_by <> OLD.created_by
        OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'ledger_transfer_terms_immutable: transfer % terms cannot change', OLD.id
            USING ERRCODE = '23514';
    END IF;

    IF NEW.state <> OLD.state AND NOT (
           (OLD.state = 'PENDING_REVIEW' AND NEW.state IN ('POSTED', 'REJECTED', 'FAILED'))
        OR (OLD.state = 'POSTED' AND NEW.state = 'REVERSED')) THEN
        RAISE EXCEPTION 'ledger_illegal_transition: transfer % cannot move from % to %', OLD.id, OLD.state, NEW.state
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER transfers_guard_update
    BEFORE UPDATE ON transfers
    FOR EACH ROW EXECUTE FUNCTION ledger_guard_transfer_update();

CREATE TRIGGER transfers_no_delete
    BEFORE DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();

-- 4. Account terms that must never change after creation --------------------------------------

CREATE FUNCTION ledger_guard_account_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.workspace_id <> OLD.workspace_id
        OR NEW.currency <> OLD.currency
        OR NEW.type <> OLD.type
        OR NEW.normal_side <> OLD.normal_side
        OR NEW.allow_negative <> OLD.allow_negative
        OR NEW.code <> OLD.code THEN
        RAISE EXCEPTION 'ledger_account_terms_immutable: account % terms cannot change', OLD.id
            USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CLOSED' AND NEW.status <> 'CLOSED' THEN
        RAISE EXCEPTION 'ledger_illegal_transition: account % is closed', OLD.id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER accounts_guard_update
    BEFORE UPDATE ON accounts
    FOR EACH ROW EXECUTE FUNCTION ledger_guard_account_update();

CREATE TRIGGER accounts_no_delete
    BEFORE DELETE ON accounts
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();

-- 5. Invariant views used by the integrity check and the Overview screen ----------------------

-- Journals whose debits and credits differ in any currency (expected: no rows).
CREATE VIEW ledger_unbalanced_journals AS
SELECT j.workspace_id, j.id AS journal_id, j.reference, l.currency,
       coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'DEBIT'), 0)  AS debits,
       coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'CREDIT'), 0) AS credits
  FROM journal_transactions j
  JOIN journal_lines l ON l.journal_id = j.id
 GROUP BY j.workspace_id, j.id, j.reference, l.currency
HAVING coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'DEBIT'), 0)
    <> coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'CREDIT'), 0);

-- Accounts whose projection differs from the journal or from active holds (expected: no rows).
CREATE VIEW ledger_projection_drift AS
SELECT a.workspace_id, a.id AS account_id, a.code,
       b.posted_minor AS projected_posted,
       coalesce(j.journal_posted, 0) AS journal_posted,
       b.held_minor AS projected_held,
       coalesce(h.active_held, 0) AS active_held
  FROM accounts a
  JOIN account_balances b ON b.account_id = a.id
  LEFT JOIN LATERAL (
        SELECT sum(CASE WHEN l.side = a.normal_side THEN l.amount_minor ELSE -l.amount_minor END) AS journal_posted
          FROM journal_lines l
         WHERE l.account_id = a.id) j ON true
  LEFT JOIN LATERAL (
        SELECT sum(amount_minor) AS active_held
          FROM holds
         WHERE account_id = a.id AND status = 'ACTIVE') h ON true
 WHERE b.posted_minor <> coalesce(j.journal_posted, 0)
    OR b.held_minor <> coalesce(h.active_held, 0);
