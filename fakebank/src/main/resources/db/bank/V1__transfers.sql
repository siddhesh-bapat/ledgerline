CREATE TABLE transfers (
    seq             bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    idempotency_key text PRIMARY KEY,
    reference       uuid        NOT NULL,
    source          text        NOT NULL,
    destination     text        NOT NULL,
    amount_minor    bigint      NOT NULL CHECK (amount_minor > 0),
    currency        char(3)     NOT NULL,
    status          text        NOT NULL CHECK (status IN ('APPROVED', 'DECLINED')),
    decline_reason  text,
    request_count   integer     NOT NULL DEFAULT 1,  -- how many times we were asked; money moves once
    created_at      timestamptz NOT NULL DEFAULT now()
);
