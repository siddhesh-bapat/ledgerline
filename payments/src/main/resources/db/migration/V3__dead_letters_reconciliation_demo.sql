CREATE TABLE dead_letters (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Position in the dead-letter topic, so a redelivered record is stored once.
    dlt_partition integer    NOT NULL,
    dlt_offset  bigint      NOT NULL,
    payment_id  uuid REFERENCES payments (id),
    message_key text,
    payload     text        NOT NULL,
    error       text        NOT NULL,
    status      text        NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'REPLAYED')),
    created_at  timestamptz NOT NULL DEFAULT now(),
    replayed_at timestamptz,
    UNIQUE (dlt_partition, dlt_offset)
);
CREATE INDEX dead_letters_open ON dead_letters (payment_id) WHERE status = 'OPEN';

CREATE TABLE reconciliation_runs (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    status            text        NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    trigger           text        NOT NULL,
    grace_seconds     bigint      NOT NULL,
    payments_checked  bigint,
    transfers_checked bigint,
    mismatch_count    bigint,
    error             text,
    started_at        timestamptz NOT NULL DEFAULT now(),
    finished_at       timestamptz
);

CREATE TABLE reconciliation_mismatches (
    id                bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id            bigint      NOT NULL REFERENCES reconciliation_runs (id),
    kind              text        NOT NULL CHECK (kind IN
        ('ONLY_IN_LEDGER', 'ONLY_AT_BANK', 'DIFFERENT_AMOUNT', 'DIFFERENT_OUTCOME')),
    transfer_key      text        NOT NULL,  -- our payment id, unless the bank has a key we never issued
    our_state         text,
    our_amount_minor  bigint,
    bank_status       text,
    bank_amount_minor bigint
);
CREATE INDEX reconciliation_mismatches_run ON reconciliation_mismatches (run_id);

-- The bank's export for the run in progress. Emptied when the run ends.
CREATE TABLE bank_statement_lines (
    run_id       bigint      NOT NULL REFERENCES reconciliation_runs (id),
    transfer_key text        NOT NULL,
    amount_minor bigint      NOT NULL,
    status       text        NOT NULL,
    created_at   timestamptz NOT NULL,
    PRIMARY KEY (run_id, transfer_key)
);

-- Used only when ledgerline.demo.enabled is true.
CREATE TABLE demo_crash_points (
    point text PRIMARY KEY,
    armed boolean NOT NULL DEFAULT false,
    last_crash_at timestamptz
);
