package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.store.OutboxStore;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finds payments whose time is up and asks a worker to look again. It never touches a payment's state itself.
 *
 * <p>It leaves alone payments that already have a message waiting, and payments parked behind an open dead letter,
 * which wait for an operator.
 */
@Component
@ConditionalOnBooleanProperty("ledgerline.roles.jobs")
class Sweeper {
    private static final Logger log = LoggerFactory.getLogger(Sweeper.class);
    private static final int BATCH = 200;

    private final JdbcClient jdbc;
    private final OutboxStore outbox;
    private final TransactionTemplate tx;
    private final LedgerlineProperties properties;

    Sweeper(JdbcClient jdbc, OutboxStore outbox, TransactionTemplate tx, LedgerlineProperties properties) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.tx = tx;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${ledgerline.sweeper-interval:500ms}")
    void sweep() {
        while (sweepBatch() == BATCH) {
            // Keep going while there is a full batch of due payments.
        }
    }

    private int sweepBatch() {
        return tx.execute(status -> {
            List<UUID> due = jdbc.sql("""
                    SELECT p.id FROM payments p
                    WHERE p.next_attempt_at <= now()
                      AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.payment_id = p.id AND o.published_at IS NULL)
                      AND NOT EXISTS (SELECT 1 FROM dead_letters d WHERE d.payment_id = p.id AND d.status = 'OPEN')
                    ORDER BY p.next_attempt_at LIMIT ? FOR UPDATE OF p SKIP LOCKED""")
                    .param(BATCH).query(UUID.class).list();
            for (UUID id : due) {
                outbox.requestProcessing(id);
                // No version bump: a worker that is still busy with this payment must be able to finish.
                jdbc.sql("""
                        UPDATE payments SET next_attempt_at = now()
                            + CASE state WHEN 'PENDING' THEN ? ELSE ? END * interval '1 millisecond' WHERE id = ?""")
                        .params(properties.pendingSweepAfter().toMillis(), properties.sweepAfter().toMillis(), id).update();
            }
            if (!due.isEmpty()) log.info("Re-queued {} payments", due.size());
            return due.size();
        });
    }
}
