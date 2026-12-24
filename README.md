# Ledgerline

A payment pipeline that does not lose or double-charge a payment when its parts crash.

It accepts payments between accounts, asks a bank to move the money, and records the result in a double-entry
ledger. You can kill a process in the middle of a payment, from the browser, and watch the books stay correct.
**All money, accounts and the bank are fake.**

| Worker killed just after the bank moved the money | 11 seconds later |
|---|---|
| ![Payment stuck in Processing](docs/img/crashed.jpg) | ![Payment succeeded on the second attempt](docs/img/recovered.jpg) |

## Architecture

```mermaid
flowchart LR
  UI[Dashboard] --> API
  C[Client] --> API[API]
  API -- payment + outbox row,<br/>one transaction --> DB[(PostgreSQL)]
  API -. rate limit .-> R[(Redis)]
  DB --> PUB[Outbox publisher]
  PUB --> K[[Kafka]]
  K --> W[Payment worker]
  W --> BANK[Fake bank]
  BANK --- BDB[(Its own<br/>PostgreSQL)]
  W -- result + ledger entries,<br/>one transaction --> DB
  J[Jobs: sweeper,<br/>reconciliation, dead letters] --> DB
  J -- compare --> BANK
```

Three ideas do most of the work:

1. **Outbox.** The payment and the message about it are saved in one transaction, so neither can exist alone.
2. **One key per payment at the bank.** Asking twice moves the money once, so retrying is always safe.
3. **"I don't know" is a state.** After a timeout the payment is `UNKNOWN` and its funds stay reserved until the bank
   gives a clear answer.

Java 25, Spring Boot 4.2, PostgreSQL 18, Kafka 4.4, Redis 8, React 19, Prometheus and Grafana.

## Run it

You need Docker with Compose and about 6 GB of memory for it. The first start downloads and builds images.

One-time setup, which creates `.env` with random local secrets:

```sh
sh scripts/setup.sh
```

On Windows PowerShell:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\setup.ps1
```

Then start everything:

```sh
docker compose up -d --wait
```

| | |
|---|---|
| Dashboard | http://localhost:8000 (asks for `ADMIN_API_KEY` from `.env`) |
| Grafana | http://localhost:3000/d/ledgerline |
| API | http://localhost:8080, contract in [docs/openapi.json](docs/openapi.json) |

`docker compose down` stops it. Adding `-v` also deletes its data.

## Demo

1. **Create demo accounts**, then **Send $25.00**. Open the payment to see its history.
2. **Send the same request again.** You get the same payment back, not a second one.
3. Under *Crash a process*, choose "Worker, after the bank moved the money", **Arm crash**, and send a payment. It
   stays in Processing, Docker restarts the worker, and it succeeds on attempt 2. The sender paid once.
4. Under *Break the bank*, choose "Moves the money, then the reply is lost" and send. It goes to Unknown, then Succeeded.
5. On the *Reconciliation* tab, click **Plant mismatch**, then **Compare now**. It is found and reported.
6. The badge at the top runs seven checks on the books. It stays green throughout.

## What is claimed, and what proves it

| Claim | Proof |
|---|---|
| A crash before or after any commit, publish or bank call neither loses nor doubles a payment | [`CrashRecoveryIT`](payments/src/test/java/dev/ledgerline/payments/CrashRecoveryIT.java) kills a real process at 10 points |
| This holds under concurrent traffic, with random kills and a faulty bank | [`ChaosIT`](payments/src/test/java/dev/ledgerline/payments/ChaosIT.java) |
| Simultaneous requests with one key create one payment | [`AcceptanceConcurrencyIT`](payments/src/test/java/dev/ledgerline/payments/AcceptanceConcurrencyIT.java), across two API instances |
| Competing payments cannot spend the same funds | same test: 20 payments of 300 against 1000, exactly 3 accepted |
| Lost replies, timeouts and errors never charge twice | [`FailureIT`](payments/src/test/java/dev/ledgerline/payments/FailureIT.java) |
| Payments are accepted while Kafka is down, and finish later | `FailureIT` |
| Duplicate messages and competing workers post once | [`PipelineIT`](payments/src/test/java/dev/ledgerline/payments/PipelineIT.java) |
| The ledger is append-only and always balances | [`LedgerGuardsIT`](payments/src/test/java/dev/ledgerline/payments/LedgerGuardsIT.java) attacks it with raw SQL |
| Reconciliation finds every kind of mismatch and changes nothing | [`ReconciliationIT`](payments/src/test/java/dev/ledgerline/payments/ReconciliationIT.java) |
| Payments continue without Redis | [`RateLimitIT`](payments/src/test/java/dev/ledgerline/payments/RateLimitIT.java) freezes Redis |
| The API contract and Grafana dashboard match the code | [`ContractIT`](payments/src/test/java/dev/ledgerline/payments/ContractIT.java) |

Every failure test ends by checking the same [seven invariants](payments/src/main/java/dev/ledgerline/payments/admin/Invariants.java).
Every test that kills a process also checks that the bank's own transfer list matches ours exactly.

The last full run, on 2026-12-23, passed all 113 tests with none skipped: 26 unit tests and 87 integration tests, in 5 min 20 s.

Run them with JDK 25 and Docker:

```sh
./mvnw verify
```

## Load test

Measured on one laptop (Intel i7-1360P, 7.6 GB of memory for Docker) that also ran the load generator, databases and
Kafka. The fake bank takes 20 to 80 ms per call. Each run lasted 60 seconds after a 15-second warm-up. Times are
in milliseconds.

| Sent per second | Finished per second | Accept p50 / p95 / p99 | Finish p50 / p95 / p99 | Errors |
|---|---|---|---|---|
| [100](loadtest/results/rate-100.txt) | 99.8 | 9.7 / 18.2 / 28.2 | 108.1 / 176.1 / 234.0 | 0 |
| [200](loadtest/results/rate-200.txt) | 198.9 | 11.6 / 19.6 / 45.1 | 124.5 / 246.8 / 333.7 | 0 |
| [100, faulty bank](loadtest/results/rate-100-faults.txt) | 95.2 | 10.0 / 18.5 / 32.5 | 112.7 / 853.0 / 2359.7 | 0 |
| [400, overload](loadtest/results/rate-400.txt) | 341.0 | 20.3 / 83.9 / 143.8 | 3357.6 / 9427.4 / 10861.4 | 0 |

"Accept" is what the client waits for. "Finish" is from accepted to a final state. At 400 a second the workers
cannot keep up, so payments queue in Kafka. None were lost, and the books were correct after every run.

```sh
docker compose --profile load run --rm loadtest --rate=200 --seconds=60
```

![Grafana after the load tests](docs/img/grafana.jpg)

## More

- [WALKTHROUGH.md](WALKTHROUGH.md): how a payment flows through the code
- [DESIGN.md](DESIGN.md): tables, state machine, failure cases
- [DECISIONS.md](DECISIONS.md): choices, alternatives and reasons
- [LIMITATIONS.md](LIMITATIONS.md): what it does not do
- [PROGRESS.md](PROGRESS.md): status and notes for whoever continues
