# Design decisions

Each entry: what was chosen, what else was considered, and why.

## Correctness

### 1. Outbox table instead of sending to Kafka directly
**Alternatives:** save the payment, then send to Kafka; change data capture (Debezium).
**Why:** a crash between "save" and "send" loses the message, and the other order announces a payment that may
not exist. Writing the message as a row in the payment's own transaction makes it one atomic step. Debezium does
this too, without polling, but adds a large component. Polling every 50 ms is enough here.

### 2. At-least-once delivery with safe duplicates, not "exactly once"
**Alternative:** Kafka transactions.
**Why:** Kafka's exactly-once covers Kafka to Kafka. It cannot include PostgreSQL or a bank's HTTP API. Duplicates
are possible at every boundary, so the worker is built so that they do no harm.

### 3. The payment id is the bank's idempotency key
**Alternative:** a new key for each attempt.
**Why:** this is what makes a resend safe. With a new key per attempt, a lost reply followed by a retry pays twice.
Breaking this on purpose made all five unclear-answer cases in `FailureIT` fail.

### 4. No database transaction during the bank call
**Alternative:** one transaction around claim, call and result.
**Why:** a slow bank would hold row locks and connections, and soon stall everything. The cost is a gap in which a
crash leaves a payment in `PROCESSING`. Redelivery and the sweeper cover that gap.

### 5. An unclear answer is a state (`UNKNOWN`), not a failure
**Alternative:** treat a timeout as a failure and release the funds.
**Why:** after a timeout the bank may have moved the money. Funds stay reserved until we know.

### 6. Look up first, then resend with the same key
**Alternative:** always resend.
**Why:** both are safe with this bank. Looking up first asks a question before it asks for money, and it exposes
contradictions. "Not found" is not proof, because the request may still be in flight, so the resend uses the same key.

### 7. Row lock on the source account when accepting
**Alternatives:** `SERIALIZABLE` isolation with retries; a stored balance with a conditional update.
**Why:** the simplest rule that prevents overspending: one spender per account at a time. Only the source is
locked, so opposite payments cannot deadlock. The cost: payments from one account are accepted one at a time.
Removing the lock made the competing-payments test fail in all five repetitions (20 accepted instead of 3).

### 8. Version check when recording a result
**Alternative:** hold a lock during the bank call.
**Why:** two workers may hold one payment. Each remembers the version it read, and only the first write matches.
A unique index on the ledger posting backs this up if the code is ever wrong.

### 9. Balances are computed, never stored
**Alternative:** a balance column.
**Why:** a stored balance can drift from the ledger. A sum cannot. It gets slower as an account's history grows,
see [LIMITATIONS.md](LIMITATIONS.md).

### 10. The database guards the ledger too
**Alternative:** checks in Java only.
**Why:** triggers make the ledger append-only and check at commit that each transaction sums to zero. They also
apply to code that does not exist yet and to someone typing SQL.

### 11. Only accepted requests use up an idempotency key
**Alternative:** store rejections too.
**Why:** "not enough funds" may stop being true. The client can add money and retry with the same key.

### 12. One sweeper, one column
**Alternative:** separate jobs for stuck `PENDING`, `PROCESSING` and `UNKNOWN` payments.
**Why:** `next_attempt_at` answers "when should someone look again?" for all of them. The sweeper only writes an
outbox row, so retries take the same path as first attempts.

### 13. Reconciliation reports and never repairs
**Alternative:** fix mismatches automatically.
**Why:** a mismatch means an assumption was wrong. Code built on that assumption should not be moving money to fix it.

### 14. A database outage never fills the dead-letter topic
**Alternative:** the same retry limit for every error.
**Why:** with PostgreSQL down, every message fails. Dead-lettering them all would turn a short outage into manual work.

## Redis

### 15. If Redis is down, rate limiting is off and payments continue
**Alternatives:** refuse requests (fail closed); a local in-memory limit.
**Why:** the limiter protects capacity, not money. Double charging is prevented by PostgreSQL. Refusing payments
because a helper is down would make it a single point of failure. After an error the API leaves Redis alone for
2 seconds, so an outage does not add a 200 ms timeout to every request. The risk is that a flood during a Redis
outage is not limited. Grafana shows it as `unavailable`.

### 16. Token bucket in a Lua script
**Alternatives:** fixed window counter; Bucket4j.
**Why:** a fixed window lets twice the limit through at its edge. The script runs atomically inside Redis, so
several API processes share one limit. It is about ten lines, so a library was not worth it.

## Structure and tools

### 17. One codebase, four processes
**Alternative:** a separate service per component.
**Why:** `api`, `publisher`, `worker` and `jobs` share tables and rules. Separate processes are what crash testing
needs. Separate repositories would add work and no safety. The fake bank is truly separate, as a bank would be.

### 18. Plain SQL (`JdbcClient`), not JPA
**Alternative:** Spring Data JPA.
**Why:** locks, `SKIP LOCKED`, `ON CONFLICT` and version checks are the point of this project. They should be visible.

### 19. 36 partitions and 36 consumers
**Alternative:** 12 of each, the first setting.
**Why:** a worker thread mostly waits for the bank (20 to 80 ms). At a target of 200 payments a second, 12
consumers finished 148.6 a second and the queue grew. 36 finished 198.9.
Results: [`rate-200-with-12-consumers.txt`](loadtest/results/rate-200-with-12-consumers.txt), [`rate-200.txt`](loadtest/results/rate-200.txt).

### 20. Load generator with a fixed schedule
**Alternatives:** k6 or Gatling; a loop that waits for each answer.
**Why:** a client that waits sends less just when the server is slow, and so hides the slowness. Here latency
counts from the scheduled send time. One Java file needs no new tool. It also checks the books afterwards.

### 21. Crashes use `Runtime.halt`
**Alternative:** throw an exception.
**Why:** an exception still runs `finally` blocks and rolls back neatly. A real crash does not.

### 22. Versions
Java 25 is the current LTS. PostgreSQL 18.7 was chosen over 19.0, which was only just released.

### 23. Small libraries beyond the given stack
springdoc generates the API contract, and Micrometer is Spring Boot's own metrics library. No other major
dependency was added.
