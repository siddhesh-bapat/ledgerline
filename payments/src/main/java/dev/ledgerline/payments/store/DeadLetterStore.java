package dev.ledgerline.payments.store;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DeadLetterStore {

    public record DeadLetter(long id, UUID paymentId, String messageKey, String payload, String error, String status,
                             Instant createdAt, Instant replayedAt) {
    }

    private static final String SELECT =
            "SELECT id, payment_id, message_key, payload, error, status, created_at, replayed_at FROM dead_letters ";

    private final JdbcClient jdbc;
    private final OutboxStore outbox;

    DeadLetterStore(JdbcClient jdbc, OutboxStore outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    public void save(int partition, long offset, String key, String payload, String error) {
        // PostgreSQL text cannot hold NUL, and a poison message may contain anything.
        jdbc.sql("""
                INSERT INTO dead_letters (dlt_partition, dlt_offset, payment_id, message_key, payload, error)
                VALUES (?, ?, (SELECT id FROM payments WHERE id::text = ?), ?, ?, ?) ON CONFLICT DO NOTHING""")
                .params(partition, offset, clean(key), clean(key), clean(payload == null ? "" : payload), clean(error))
                .update();
    }

    public List<DeadLetter> list(String status) {
        return jdbc.sql(SELECT + "WHERE status = ? ORDER BY id DESC LIMIT 200").param(status)
                .query(DeadLetter.class).list();
    }

    public Optional<DeadLetter> find(long id) {
        return jdbc.sql(SELECT + "WHERE id = ?").param(id).query(DeadLetter.class).optional();
    }

    /**
     * Sends the message again, through the outbox so that marking and sending cannot come apart. Replaying is safe
     * because a worker decides from the payment's state. If the message is still bad it returns as a new dead letter.
     *
     * @return false if it was already replayed
     */
    @Transactional
    public boolean replay(long id) {
        if (jdbc.sql("UPDATE dead_letters SET status = 'REPLAYED', replayed_at = now() WHERE id = ? AND status = 'OPEN'")
                .param(id).update() == 0) return false;
        DeadLetter d = find(id).orElseThrow();
        outbox.add(UUID.randomUUID(), d.paymentId(), d.messageKey() == null ? "" : d.messageKey(), d.payload());
        return true;
    }

    private static String clean(String s) {
        return s == null ? null : s.replace('\0', '\uFFFD');
    }
}
