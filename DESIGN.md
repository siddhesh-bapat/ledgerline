# Ledgerline design

Ledgerline accepts payments between two fake accounts, asks a fake bank to move the money, and records
the result in a double-entry ledger. The goal is narrow: **a crash, retry or duplicate at any point must
not lose a payment or charge it twice.** Reasons for the choices below are in [DECISIONS.md](DECISIONS.md).

## Components

```mermaid
flowchart LR
  UI[Dashboard<br/>React + nginx] --> API
  C[Client] --> API[api role]
  API --> DB[(PostgreSQL<br/>payments)]
  API -. rate limit .-> R[(Redis)]
  PUB[publisher role] --> DB
  PUB --> K[[Kafka<br/>payments.requested]]
  K --> W[worker role]
  W --> DB
  W --> BANK[Fake bank]
  BANK --> BDB[(PostgreSQL<br/>bank)]
  W -- poison --> DLT[[payments.requested.dlt]]
  DLT --> J[jobs role<br/>sweeper, reconciliation,<br/>dead letters, gauges]
  J --> DB
  J --> BANK
  P[Prometheus] --> G[Grafana]
```

`api`, `publisher`, `worker` and `jobs` are one codebase and one image. Switches such as
`LEDGERLINE_ROLES_WORKER=true` decide what a process does, so each can crash on its own.
The fake bank is a different service with its own database. The two share no code or tables.

## Tables (payments database)

| Table | Purpose | Guard enforced by the database |
|---|---|---|
| `accounts` | customer and system accounts | USD only |
| `payments` | current state, `version`, `attempt_count`, `next_attempt_at` | positive amount, source differs from destination |
| `idempotency_keys` | request hash and stored response | primary key `(client_id, key)` |
| `reservations` | funds held for a payment | one per payment |
| `ledger_transactions`, `ledger_entries` | double-entry books | append-only; every transaction sums to zero at commit; one posting per payment |
| `payment_events` | every state change, with reason and actor | append-only |
| `outbox` | events waiting for Kafka | written in the same transaction as the change |
| `dead_letters` | messages the worker gave up on | one row per DLT offset |
| `reconciliation_runs`, `reconciliation_mismatches` | what each run found | |

Changes from the original brief:

- `payments.next_attempt_at` lets one sweeper query cover every kind of stuck payment.
- `POST /accounts/{id}/fund` also requires an `Idempotency-Key`. Otherwise a retried funding call would double the money.
- `accounts.label` is an optional display name for demos.

`balance = SUM(ledger_entries)` and `available = balance - SUM(active reservations)`. Neither is stored.

## State machine

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> PROCESSING: worker claims it
  PROCESSING --> SUCCEEDED: bank approved
  PROCESSING --> FAILED: bank declined
  PROCESSING --> UNKNOWN: timeout, 5xx, dropped connection
  UNKNOWN --> SUCCEEDED: lookup or safe resend
  UNKNOWN --> FAILED: lookup or safe resend
  UNKNOWN --> NEEDS_REVIEW: attempts used up, or the bank contradicts us
  NEEDS_REVIEW --> SUCCEEDED: admin, with reason
  NEEDS_REVIEW --> FAILED: admin, with reason
```

## Accepting a payment

```mermaid
sequenceDiagram
  participant C as Client
  participant A as API
  participant D as PostgreSQL
  C->>A: POST /payments + Idempotency-Key
  A->>D: BEGIN
  A->>D: INSERT idempotency key ON CONFLICT DO NOTHING
  Note over A,D: a concurrent twin waits here until we commit
  A->>D: lock source account, compute available funds
  A->>D: INSERT payment, reservation, event, outbox row
  A->>D: store the response, COMMIT
  A-->>C: 202 PENDING
```

## Processing a payment

```mermaid
sequenceDiagram
  participant P as Publisher
  participant K as Kafka
  participant W as Worker
  participant D as PostgreSQL
  participant B as Fake bank
  P->>D: lock unpublished outbox rows
  P->>K: send (acks=all), wait for ack
  P->>D: set published_at, COMMIT
  K->>W: message
  W->>D: claim: PENDING to PROCESSING, COMMIT
  Note over W,D: no database transaction is open during the bank call
  W->>B: POST /transfers, Idempotency-Key = payment id
  B-->>W: APPROVED
  W->>D: SUCCEEDED + ledger entries + reservation, COMMIT
  W->>K: commit offset
```

## The bank moved the money but we never heard

```mermaid
sequenceDiagram
  participant W as Worker
  participant D as PostgreSQL
  participant B as Fake bank
  participant S as Sweeper
  W->>B: POST /transfers
  B->>B: records the transfer
  B--xW: response lost
  W->>D: UNKNOWN, next_attempt_at = backoff + jitter (funds stay reserved)
  S->>D: due, so write a new outbox row
  Note over S,W: outbox, Kafka, worker as usual
  W->>B: GET /transfers/{payment id}
  alt found
    B-->>W: APPROVED
    W->>D: SUCCEEDED + ledger entries
  else not found (perhaps still in flight)
    W->>B: POST /transfers, same Idempotency-Key
  end
```

## Failure cases

| Crash or fault | State left behind | What repairs it |
|---|---|---|
| API dies before commit | nothing | client retries with the same key |
| API dies after commit, before replying | payment accepted | retry returns the stored response |
| Publisher dies before sending | outbox row unpublished | next poll sends it |
| Publisher dies after sending, before commit | row unpublished, message sent | sent twice; worker treats the duplicate as harmless |
| Worker dies before the claim commits | PENDING | Kafka redelivers |
| Worker dies after claim, before the bank call | PROCESSING | redelivery looks up, gets "not found", resends same key |
| Worker dies after the bank call | PROCESSING, money moved | redelivery looks up, records SUCCEEDED |
| Worker dies before the result commits | PROCESSING, rolled back | same as above |
| Worker dies before the offset commit | final state | redelivery sees a final state and stops |
| Two workers hold one payment | both may call the bank | bank deduplicates; `version` lets one write win; a unique index backs it up |
| Bank times out, returns 5xx or drops the connection | UNKNOWN | lookup, then same-key resend, with backoff |
| Bank stays unreachable | UNKNOWN then NEEDS_REVIEW | admin decides, with a reason |
| Message cannot be parsed, or names no payment | dead letter | admin replays it |
| Kafka loses a message | PENDING too long | sweeper writes a new outbox row |
| PostgreSQL is down | unchanged | worker keeps retrying and does not dead-letter |
| Redis is down | unchanged | rate limiting fails open; correctness never depends on Redis |

## API

The full contract is in [docs/openapi.json](docs/openapi.json), generated from the code and checked by a test.
Clients send `Authorization: Bearer <key>`. `/admin/**` accepts only the admin key.
Errors are RFC 9457 `application/problem+json` with a stable `code` and a `requestId`.
