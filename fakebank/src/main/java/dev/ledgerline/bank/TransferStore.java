package dev.ledgerline.bank;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TransferStore {

    record Transfer(long seq, String idempotencyKey, UUID reference, String source, String destination, long amountMinor,
                    String currency, String status, String declineReason, int requestCount, Instant createdAt) {
    }

    private final JdbcClient jdbc;

    TransferStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Records the transfer, or returns the one already stored under this key. One statement, so it is race-free. */
    Transfer apply(String key, TransferController.TransferRequest r, boolean decline) {
        return jdbc.sql("""
                INSERT INTO transfers (idempotency_key, reference, source, destination, amount_minor, currency, status, decline_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO UPDATE SET request_count = transfers.request_count + 1
                RETURNING *""")
                .params(key, UUID.randomUUID(), r.source(), r.destination(), r.amountMinor(), r.currency(),
                        decline ? "DECLINED" : "APPROVED", decline ? "Declined by the bank" : null)
                .query(Transfer.class).single();
    }

    Optional<Transfer> find(String key) {
        return jdbc.sql("SELECT * FROM transfers WHERE idempotency_key = ?").param(key).query(Transfer.class).optional();
    }

    List<Transfer> export(long after, int limit) {
        return jdbc.sql("SELECT * FROM transfers WHERE seq > ? ORDER BY seq LIMIT ?").params(after, limit)
                .query(Transfer.class).list();
    }

    // Mismatches planted on purpose, for the reconciliation demo ------------------------------------

    String plantBankOnly() {
        String key = "planted-" + UUID.randomUUID();
        jdbc.sql("INSERT INTO transfers (idempotency_key, reference, source, destination, amount_minor, currency, status, created_at) "
                + "VALUES (?, ?, 'planted', 'planted', 4242, 'USD', 'APPROVED', now() - interval '1 day')")
                .params(key, UUID.randomUUID()).update();
        return key;
    }

    Optional<String> change(String assignment, String key) {
        return target(key).map(k -> {
            jdbc.sql("UPDATE transfers SET " + assignment + " WHERE idempotency_key = ?").param(k).update();
            return k;
        });
    }

    Optional<String> forget(String key) {
        return target(key).map(k -> {
            jdbc.sql("DELETE FROM transfers WHERE idempotency_key = ?").param(k).update();
            return k;
        });
    }

    private Optional<String> target(String key) {
        if (key != null) return find(key).map(Transfer::idempotencyKey);
        return jdbc.sql("SELECT idempotency_key FROM transfers WHERE status = 'APPROVED' AND source <> 'planted' "
                + "ORDER BY seq DESC LIMIT 1").query(String.class).optional();
    }
}
