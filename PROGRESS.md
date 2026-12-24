# Progress

For whoever continues, including a new AI session. Last updated 2026-12-23.

## Status

| Stage | Status |
|---|---|
| 1. API, ledger, idempotency | done |
| 2. Outbox, Kafka, worker, fake bank | done |
| 3. Failures, sweeper, dead letters, reconciliation | done |
| 4. Load test, metrics, Grafana | done |
| 5. React dashboard, Redis rate limiting | done |
| 6. AWS | **not started. Only if the owner asks.** Explain the cost and get approval first, and document teardown |

The last full run, on 2026-12-23, passed all 113 tests with none skipped: 26 unit tests and 87 integration tests, in 5 min 20 s.

## Where things are

| Path | What |
|---|---|
| `payments/` | the pipeline: one codebase, four roles set by `LEDGERLINE_ROLES_*` |
| `fakebank/` | the bank, with its own database and fault injection |
| `dashboard/` | React app and the nginx proxy that holds its keys |
| `loadtest/` | load generator and raw results |
| `observability/` | Prometheus and Grafana configuration |
| `payments/src/test/.../support/` | `TestSystem` starts roles in-process, or as real processes that can be killed |

## Commands

- All tests: `./mvnw verify` (JDK 25 and Docker; stop the Compose stack first if memory is tight)
- One test: `./mvnw verify -Dit.test=CrashRecoveryIT`
- After changing the API: `./mvnw verify -Dit.test=ContractIT -Dopenapi.update=true`, then review `docs/openapi.json`
- Rebuild and start: `docker compose up -d --build --wait`

## Easy to trip over

- Environment names drop dashes: `ledgerline.client-keys.x` is `LEDGERLINE_CLIENTKEYS_X`.
- Compose sets 6 bank attempts so the demo reaches review quickly. The code default is 8.
- Hikari's `connection-timeout` must be plain milliseconds.
- Only the `api` service builds the payments image. The other roles reuse it.
- Do not add a database transaction around `BankClient`, and do not generate a new bank key per attempt.

## Ideas for next steps

Balance snapshots, CI, dashboard tests, a database role without owner rights, reconciliation by day.
