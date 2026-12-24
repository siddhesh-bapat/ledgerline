# Limitations

What this project does not do, or does only for a demo.

## Not production-ready by design
- **Everything is fake.** The bank is a small service in this repo. A real bank may not offer idempotency keys or a
  reliable lookup. Without either, an unclear answer cannot be resolved safely by code alone.
- **Single nodes.** One PostgreSQL, one Kafka broker, one Redis. If the PostgreSQL disk is lost, payments are lost.
  "Never loses a payment" here means process crashes, lost messages and lost replies, not lost disks.
- **Simple access control.** One admin key, no users or roles. Any client key can read all payments and accounts.
- **The local dashboard is open to this machine.** Its proxy adds a client key, so anyone on this computer can send
  fake payments. Admin actions still need the admin key. Ports are bound to 127.0.0.1.
- **No TLS** between services, and Kafka and Redis have no passwords. They are only reachable inside Docker's network.
- **Demo mode is on in Compose.** An admin can crash processes. It is off by default in the application.

## Will not scale as is
- **Balances are summed** from all ledger entries. Long account histories will slow down accepting a payment.
  The usual fix is periodic balance snapshots.
- **Payments from one account are accepted one at a time**, because of the row lock. The load test spreads its load
  over 200 accounts and does not measure one busy account.
- **Reconciliation compares everything** on every run. A real one would work through closed days.
- **Nothing is cleaned up.** Outbox rows and idempotency keys are kept forever.

## Gaps in correctness checks
- **Reconciliation compares existence, outcome and amount, not accounts.** Our own accounts are covered by the
  invariants, but a bank that paid the wrong account would not be noticed.
- **A wrong admin decision is possible.** If an admin marks a payment `FAILED` and the bank then turns out to have
  moved the money, only reconciliation finds it, and nothing repairs it.
- **The table owner can remove the triggers** that protect the ledger. In production the application would use a
  database role without that right.
- **Fault seeds are only partly repeatable.** A seed fixes the sequence of faults. Which payment gets which fault
  depends on timing.

## Gaps in testing
- **Load numbers come from one laptop**, with the load generator, databases, Kafka and all services on it. They
  show behaviour under load, not what production hardware would do. Each run lasted 60 seconds.
- **At 400 payments a second it falls behind.** It finished 341 a second, and the slowest 5% took over 9 seconds.
- **No automated tests for the dashboard.** It was checked by hand in a browser.
- **No CI.** Tests run locally with `./mvnw verify`.
- **PostgreSQL failure is tested only as an unreachable database**, not as a crash of the database server itself.
- **Only tried on Windows 11** with Docker Desktop.
