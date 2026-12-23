CREATE TABLE outbox (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     uuid        NOT NULL UNIQUE,
    payment_id   uuid,                 -- NULL only when replaying a message that names no payment
    message_key  text        NOT NULL,
    payload      text        NOT NULL,  -- text, not jsonb: replays must reproduce the original bytes
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
CREATE INDEX outbox_backlog ON outbox (id) WHERE published_at IS NULL;
CREATE INDEX outbox_backlog_by_payment ON outbox (payment_id) WHERE published_at IS NULL;
