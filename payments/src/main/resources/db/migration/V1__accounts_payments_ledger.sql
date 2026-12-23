CREATE TABLE accounts (
    id         uuid PRIMARY KEY,
    type       text        NOT NULL CHECK (type IN ('CUSTOMER', 'SYSTEM')),
    label      text,
    currency   char(3)     NOT NULL CHECK (currency = 'USD'),
    created_at timestamptz NOT NULL DEFAULT now()
);

-- Money enters the books only from here, so its balance is the negative of everything ever funded.
INSERT INTO accounts (id, type, label, currency)
VALUES ('00000000-0000-0000-0000-000000000001', 'SYSTEM', 'System funding', 'USD');

CREATE TABLE payments (
    id                     uuid PRIMARY KEY,
    client_id              text        NOT NULL,
    source_account_id      uuid        NOT NULL REFERENCES accounts (id),
    destination_account_id uuid        NOT NULL REFERENCES accounts (id),
    amount_minor           bigint      NOT NULL CHECK (amount_minor > 0),
    currency               char(3)     NOT NULL CHECK (currency = 'USD'),
    state                  text        NOT NULL CHECK (state IN
        ('PENDING', 'PROCESSING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'NEEDS_REVIEW')),
    version                integer     NOT NULL DEFAULT 0,
    attempt_count          integer     NOT NULL DEFAULT 0,
    -- When the sweeper should look at this payment. NULL once no automatic work is left.
    next_attempt_at        timestamptz,
    created_at             timestamptz NOT NULL DEFAULT now(),
    updated_at             timestamptz NOT NULL DEFAULT now(),
    CHECK (source_account_id <> destination_account_id),
    CHECK ((next_attempt_at IS NOT NULL) = (state IN ('PENDING', 'PROCESSING', 'UNKNOWN')))
);
CREATE INDEX payments_recent ON payments (created_at DESC, id DESC);
CREATE INDEX payments_by_state ON payments (state, created_at DESC, id DESC);
CREATE INDEX payments_due ON payments (next_attempt_at) WHERE next_attempt_at IS NOT NULL;

CREATE TABLE idempotency_keys (
    client_id       text        NOT NULL,
    key             text        NOT NULL,
    request_hash    text        NOT NULL,
    payment_id      uuid REFERENCES payments (id),  -- NULL for funding requests
    response_status integer,
    response_body   text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, key)
);

CREATE TABLE reservations (
    payment_id   uuid PRIMARY KEY REFERENCES payments (id),
    account_id   uuid        NOT NULL REFERENCES accounts (id),
    amount_minor bigint      NOT NULL CHECK (amount_minor > 0),
    status       text        NOT NULL CHECK (status IN ('ACTIVE', 'CONSUMED', 'RELEASED')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX reservations_active ON reservations (account_id) INCLUDE (amount_minor) WHERE status = 'ACTIVE';

CREATE TABLE ledger_transactions (
    id          uuid PRIMARY KEY,
    kind        text        NOT NULL CHECK (kind IN ('FUNDING', 'PAYMENT', 'CORRECTION')),
    payment_id  uuid REFERENCES payments (id),
    description text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CHECK (kind <> 'PAYMENT' OR payment_id IS NOT NULL)
);
-- The last line of defence against a double charge: a payment can be posted once, whatever the code does.
CREATE UNIQUE INDEX ledger_one_posting_per_payment ON ledger_transactions (payment_id) WHERE kind = 'PAYMENT';

CREATE TABLE ledger_entries (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id uuid        NOT NULL REFERENCES ledger_transactions (id),
    account_id     uuid        NOT NULL REFERENCES accounts (id),
    amount_minor   bigint      NOT NULL CHECK (amount_minor <> 0),
    currency       char(3)     NOT NULL CHECK (currency = 'USD'),
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ledger_entries_balance ON ledger_entries (account_id) INCLUDE (amount_minor);
CREATE INDEX ledger_entries_transaction ON ledger_entries (transaction_id);

CREATE TABLE payment_events (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id uuid        NOT NULL REFERENCES payments (id),
    old_state  text,
    new_state  text        NOT NULL,
    reason     text        NOT NULL,
    actor      text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX payment_events_payment ON payment_events (payment_id, id);

-- Append-only tables -----------------------------------------------------------------------------
CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END $$;

CREATE TRIGGER append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_events
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

-- Entries may only be added by the database transaction that created their ledger transaction.
-- Both timestamps are the start time of the database transaction, so they match exactly.
CREATE FUNCTION reject_late_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ledger_transactions t
                   WHERE t.id = NEW.transaction_id AND t.created_at = transaction_timestamp()) THEN
        RAISE EXCEPTION 'ledger transaction % is closed', NEW.transaction_id
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER no_late_entries BEFORE INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION reject_late_entry();

-- Checked at commit, when all entries of the transaction are present. Hanging it on the parent row
-- also catches a ledger transaction that has no entries at all.
CREATE FUNCTION check_ledger_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE total numeric; entries integer;
BEGIN
    SELECT coalesce(sum(amount_minor), 0), count(*) INTO total, entries
    FROM ledger_entries WHERE transaction_id = NEW.id;
    IF total <> 0 OR entries < 2 THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced: % entries sum to %', NEW.id, entries, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER balanced AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_ledger_balanced();
