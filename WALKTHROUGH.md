# Walkthrough

For explaining this project out loud. Read it with the code open.

## 1. One payment, step by step

Paths are under `payments/src/main/java/dev/ledgerline/payments/`.

**1. The request arrives.** `POST /payments` with an `Idempotency-Key` header, which is a unique id the client makes up
for this one payment.
- `api/AuthFilter` checks the API key. `api/RateLimitFilter` asks Redis whether this client is sending too fast.

**2. The API accepts it**, in one database transaction (`intake/PaymentIntake.accept`).
- `intake/IdempotentRequests` inserts the key. If it already exists, the stored answer is returned and nothing else happens.
- The source account is locked, and its available funds are computed: ledger balance minus reservations.
- The payment (`PENDING`), a reservation, a history event and an **outbox row** are inserted.
- Commit, then reply `202 Accepted`. No money has moved yet. The funds are only held.

**3. The publisher sends the message** (`outbox/OutboxPublisher`).
- It reads unpublished outbox rows, sends them to Kafka, waits for the acknowledgement, then marks them published.
- If it dies after sending and before marking, the message goes out twice. That is allowed.

**4. The worker claims the payment** (`worker/PaymentListener`, then `worker/PaymentProcessor`).
- Transaction one: `PENDING` becomes `PROCESSING`, and it commits.
- What to do depends on the payment's saved state, never on the message. That is why duplicates do no harm.

**5. The worker calls the bank** (`worker/BankClient`), with no transaction open.
- The payment id is the bank's idempotency key, so the bank moves the money once however often it is asked.

**6. The worker records the answer** (`worker/Settlement`), in transaction two.
- Approved: `SUCCEEDED`, two ledger entries (minus from one account, plus to the other), reservation used up.
- Declined: `FAILED`, reservation released.
- No clear answer: `UNKNOWN`, funds stay reserved, try again later.
- The update only applies if the payment's `version` is still the one the worker read. Of two workers, one wins.

**7. If anything got stuck**, `jobs/Sweeper` finds payments whose `next_attempt_at` has passed and writes a new outbox
row. The worker then asks the bank "do you know this payment?" before it sends anything again.

**8. As a last check**, `jobs/Reconciliation` compares our ledger with the bank's own list and reports differences.

## 2. The crash worth knowing by heart

The worker dies right after the bank moved the money and before we saved that.

- Our database says `PROCESSING`. The bank says approved. The Kafka offset was not committed.
- After restart, Kafka delivers the message again. The worker sees `PROCESSING`, so an earlier attempt may have
  reached the bank. It looks the payment up, finds it approved, and records `SUCCEEDED`.
- Had the lookup said "not found", it would resend with the same key, which is also safe.

## 3. Why each tool is there

| Tool | Its job here | What breaks without it |
|---|---|---|
| **PostgreSQL** | The only source of truth. Transactions, locks and constraints keep the books right | Everything |
| **Kafka** | A durable queue between accepting and processing. Holds the backlog if workers are slow or down | Accepting a payment would have to wait for the bank |
| **Redis** | A rate limit shared by all API processes | Only the limit. Payments continue |
| **Spring Boot** | Web server, configuration, transactions, Kafka client, metrics | You would wire these up by hand |
| **Flyway** | Numbered SQL files that build the database the same way everywhere | Databases drift apart |
| **Testcontainers** | Starts real PostgreSQL, Kafka and Redis in Docker for the tests | Tests against fakes, which do not lock or fail like the real ones |
| **Prometheus and Grafana** | Prometheus collects numbers from each process, Grafana draws them | You would not see a growing queue |
| **React** | A page for running the demo and seeing the state of the system | The demo would need a terminal |

**Terms for the tools new to you**
- *Topic, partition, offset (Kafka).* A topic is a named log, split into partitions. Each partition is read by one
  consumer in the group. The offset is how far that consumer has got. We commit it after the work is done, so a crash means "again", never "skipped".
- *Consumer lag.* Messages waiting to be read. If it keeps growing, the workers are too slow.
- *Dead-letter topic.* Where a message goes when it can never succeed, so it does not block the others.
- *Bean (Spring).* An object that Spring creates and passes to the constructors that need it.
- *`TransactionTemplate` (Spring).* Runs a block of code in one database transaction.
- *p99.* 99% of requests were faster than this.

## 4. Likely interview questions

**Why not just send to Kafka after saving the payment?**
A crash between the two loses the message, and the payment sits there forever. Sending first is worse: the message may
name a payment that was never saved. The outbox makes both one transaction.

**Is this exactly-once?**
No. Delivery is at least once. The *effect* happens once, because the bank deduplicates by payment id, the version
check lets one worker record the result, and a unique index allows one ledger posting per payment.

**Two identical requests arrive at the same moment. What happens?**
Both insert the same idempotency key. The primary key makes the second wait until the first commits. It then finds the
stored response and returns it. No separate lock is needed. If the first rolled back, the second goes ahead.

**What if the same key comes with a different body?**
409 Conflict. A hash of the request is stored with the key. Guessing which one the client meant would be dangerous.

**How do you stop two payments from spending the same money?**
The source account's row is locked while funds are checked and reserved. The test sends 20 payments of 300 against a
balance of 1000, through two API processes, and exactly 3 succeed. When I tested it without the lock, all 20 were accepted.

**The bank times out. Did the payment fail?**
We don't know, and that is the point of `UNKNOWN`. Funds stay reserved, and the worker looks it up later. After a set
number of attempts it becomes `NEEDS_REVIEW` and a person decides, with a recorded reason.

**Why not hold the transaction open during the bank call?**
A slow bank would tie up connections and locks until nothing else could run.

**What if Redis is down?**
Payments continue without a rate limit. Redis protects capacity, not correctness. The API also stops asking it for 2
seconds after an error, so requests do not each wait for a timeout.

**What if PostgreSQL is down?**
The API answers 503 and the client retries with the same key. Workers keep retrying and put nothing in the dead-letter
topic, because the messages are fine.

**What if Kafka is down?**
Payments are still accepted. They wait in the outbox and are processed when Kafka returns.

**Why is money stored as whole cents?**
Decimal fractions such as 0.1 have no exact floating-point form, so errors add up.

**Why double entry?**
Every movement is written as a minus and an equal plus. If the total is not zero, something is wrong, and the database
refuses to commit it. Rows are never edited, so the history can be trusted.

**What limits throughput?**
How many bank calls run at once. Each worker thread mostly waits. With 12 consumers it finished 148.6 a second at a
target of 200, and the queue grew. With 36 it finished 198.9. At a target of 400 it reached 341 and fell behind.

**What would you change for real production?**
Replicated databases and brokers, balance snapshots instead of summing the whole ledger, per-client permissions, TLS,
reconciliation by day, clean-up of old rows, and alerts on lag, `NEEDS_REVIEW` and mismatches. See
[LIMITATIONS.md](LIMITATIONS.md).

**How do you know the tests would catch a bug?**
I broke the code on purpose. Without the account lock, the overspending test failed every time. With a random bank key,
all five unclear-answer tests failed.

**Did you use AI?**
Say yes and be specific: Claude wrote the code from your requirements. What an interviewer can fairly test is whether
you understand it. Before using this in an interview, make a few changes yourself. Good first ones: remove the account
lock and watch the test fail, add a new fault to the bank, or add balance snapshots.

## 5. Resume bullets

Every number is from [`loadtest/results`](loadtest/results) or the test suite. "On one laptop" belongs with the numbers.

- Built a crash-safe payment pipeline (Java 25, Spring Boot, PostgreSQL, Kafka, Redis) using a transactional outbox,
  idempotency keys and a double-entry ledger; no payment was lost or double-charged in tests that kill processes at 10 points around
  every commit, publish and bank call.
- Sustained 200 payments/s on one laptop with zero errors, with p99 of 45 ms to accept and 334 ms to finish; raised finished throughput
  from 149/s to 199/s by using load tests to find that worker concurrency was the limit.
- Wrote 113 automated tests against real PostgreSQL, Kafka and Redis, including chaos tests that combine random process kills,
  bank faults and duplicate requests, and built a React dashboard and Grafana monitoring to demo recovery live.

"Built" is only fair once you can explain and change the code yourself.

## 6. Two-minute demo

Before: `docker compose up -d --wait`, open http://localhost:8000, enter the admin key, click **Create demo accounts**.

| Time | Do | Say |
|---|---|---|
| 0:00 | Point at the page | "This moves money between accounts through a bank. All fake. The badge runs seven checks on the books, live." |
| 0:10 | **Send $25.00**, open the payment | "Accepted right away, then processed through Kafka. Here is its full history." |
| 0:25 | **Send the same request again** | "Clients retry. Same key, same payment, no second charge." |
| 0:35 | Choose "Worker, after the bank moved the money", **Arm crash**, send | "Now the worst moment: the bank has paid, and my worker dies before saving that." |
| 0:50 | Point at Processing and the reserved funds | "We don't know the result, so the money stays reserved. We neither lose it nor send it again blindly." |
| 1:05 | Wait for Succeeded (it took 11 seconds when tested) | "The worker restarted, asked the bank about this payment id, and recorded the answer. Two attempts, one charge." |
| 1:20 | *Reconciliation* tab, **Plant mismatch**, **Compare now** | "And if some assumption of mine is wrong, this compares both sets of books. It reports and never repairs." |
| 1:40 | Open Grafana | "Queues, retries and unclear payments, for whoever is on call." |
| 1:50 | Back to the badge | "Still seven of seven. The same checks run after every crash test." |

If recovery is slow, keep talking: Kafka waits up to 10 seconds before it gives a dead worker's messages to someone else.
