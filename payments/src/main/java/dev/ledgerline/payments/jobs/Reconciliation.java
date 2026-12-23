package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.worker.BankClient;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Compares our ledger with the bank's transfer list and records every difference. It never repairs anything:
 * a mismatch means some assumption is wrong, and code built on that assumption should not be the one to fix it.
 */
@Component
public class Reconciliation {
    private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);
    private static final int PAGE = 1000;

    public record Run(long id, String status, String trigger, long graceSeconds, Long paymentsChecked,
                      Long transfersChecked, Long mismatchCount, String error, Instant startedAt, Instant finishedAt) {
    }

    public record Mismatch(long id, long runId, String kind, String transferKey, String ourState, Long ourAmountMinor,
                           String bankStatus, Long bankAmountMinor) {
    }

    /**
     * Our side is what was posted to the ledger, not what the payments table claims. A pair is judged only if neither
     * side changed during the grace period, so payments still in progress are not reported.
     */
    private static final String COMPARE = """
            INSERT INTO reconciliation_mismatches
                (run_id, kind, transfer_key, our_state, our_amount_minor, bank_status, bank_amount_minor)
            SELECT :run, kind, transfer_key, state, posted, bank_status, bank_amount FROM (
                SELECT coalesce(ours.id::text, bank.transfer_key) AS transfer_key, ours.state, ours.posted,
                       bank.status AS bank_status, bank.amount_minor AS bank_amount,
                       CASE
                           WHEN ours.posted IS NOT NULL AND bank.transfer_key IS NULL THEN 'ONLY_IN_LEDGER'
                           WHEN ours.posted IS NOT NULL AND bank.status <> 'APPROVED' THEN 'DIFFERENT_OUTCOME'
                           WHEN ours.posted <> bank.amount_minor THEN 'DIFFERENT_AMOUNT'
                           WHEN ours.posted IS NULL AND bank.status = 'APPROVED' AND ours.state = 'FAILED' THEN 'DIFFERENT_OUTCOME'
                           WHEN ours.posted IS NULL AND bank.status = 'APPROVED' THEN 'ONLY_AT_BANK'
                       END AS kind
                FROM (SELECT p.id, p.state, p.updated_at,
                             (SELECT sum(e.amount_minor) FROM ledger_transactions t
                              JOIN ledger_entries e ON e.transaction_id = t.id AND e.amount_minor > 0
                              WHERE t.payment_id = p.id AND t.kind = 'PAYMENT') AS posted
                      FROM payments p) ours
                FULL JOIN (SELECT * FROM bank_statement_lines WHERE run_id = :run) bank
                       ON bank.transfer_key = ours.id::text
                WHERE coalesce(ours.updated_at, '-infinity') <= :cutoff
                  AND coalesce(bank.created_at, '-infinity') <= :cutoff
            ) compared WHERE kind IS NOT NULL""";

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;
    private final BankClient bank;
    private final TransactionTemplate tx;

    Reconciliation(JdbcClient jdbc, JdbcTemplate batch, BankClient bank, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.batch = batch;
        this.bank = bank;
        this.tx = tx;
    }

    public Run run(String trigger, Duration grace) {
        long id = jdbc.sql("INSERT INTO reconciliation_runs (status, trigger, grace_seconds) VALUES ('RUNNING', ?, ?) RETURNING id")
                .params(trigger, grace.toSeconds()).query(Long.class).single();
        try {
            // Fixed before the export starts: anything newer than this may be missing from the bank's list.
            Timestamp cutoff = jdbc.sql("SELECT now() - ? * interval '1 second'").param(grace.toSeconds())
                    .query(Timestamp.class).single();
            long transfers = importStatement(id);
            tx.executeWithoutResult(status -> {
                int mismatches = jdbc.sql(COMPARE).param("run", id).param("cutoff", cutoff).update();
                jdbc.sql("DELETE FROM bank_statement_lines WHERE run_id = ?").param(id).update();
                jdbc.sql("""
                        UPDATE reconciliation_runs SET status = 'COMPLETED', finished_at = clock_timestamp(),
                            payments_checked = (SELECT count(*) FROM payments), transfers_checked = ?, mismatch_count = ?
                        WHERE id = ?""").params(transfers, mismatches, id).update();
                if (mismatches > 0) log.warn("Reconciliation run {} found {} mismatches", id, mismatches);
            });
        } catch (RuntimeException e) {
            log.warn("Reconciliation run {} failed", id, e);
            jdbc.sql("DELETE FROM bank_statement_lines WHERE run_id = ?").param(id).update();
            jdbc.sql("UPDATE reconciliation_runs SET status = 'FAILED', finished_at = clock_timestamp(), error = ? WHERE id = ?")
                    .params(e.getClass().getSimpleName(), id).update();
        }
        return find(id).orElseThrow();
    }

    private long importStatement(long run) {
        long after = 0;
        long total = 0;
        while (true) {
            List<BankClient.Transfer> page = bank.export(after, PAGE);
            batch.batchUpdate("INSERT INTO bank_statement_lines (run_id, transfer_key, amount_minor, status, created_at) "
                    + "VALUES (?, ?, ?, ?, ?)", page.stream().map(t -> new Object[] {run, t.idempotencyKey(),
                    t.amountMinor(), t.status(), Timestamp.from(t.createdAt())}).toList());
            total += page.size();
            if (page.size() < PAGE) return total;
            after = page.getLast().seq();
        }
    }

    public Optional<Run> find(long id) {
        return jdbc.sql("SELECT * FROM reconciliation_runs WHERE id = ?").param(id).query(Run.class).optional();
    }

    public List<Run> latest(int limit) {
        return jdbc.sql("SELECT * FROM reconciliation_runs ORDER BY id DESC LIMIT ?").param(limit).query(Run.class).list();
    }

    public Optional<Run> latestCompleted() {
        return jdbc.sql("SELECT * FROM reconciliation_runs WHERE status = 'COMPLETED' ORDER BY id DESC LIMIT 1")
                .query(Run.class).optional();
    }

    public List<Mismatch> mismatches(long run) {
        return jdbc.sql("SELECT * FROM reconciliation_mismatches WHERE run_id = ? ORDER BY id LIMIT 1000").param(run)
                .query(Mismatch.class).list();
    }
}
