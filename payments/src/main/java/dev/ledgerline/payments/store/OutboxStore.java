package dev.ledgerline.payments.store;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class OutboxStore {

    public record Row(long id, UUID eventId, String messageKey, String payload) {
    }

    private final JdbcClient jdbc;

    OutboxStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Asks a worker to look at a payment. The message says which payment, never what to do: state decides that. */
    public void requestProcessing(UUID paymentId) {
        UUID eventId = UUID.randomUUID();
        add(eventId, paymentId, paymentId.toString(),
                "{\"eventId\":\"%s\",\"paymentId\":\"%s\"}".formatted(eventId, paymentId));
    }

    public void add(UUID eventId, UUID paymentId, String messageKey, String payload) {
        jdbc.sql("INSERT INTO outbox (event_id, payment_id, message_key, payload) VALUES (?, ?, ?, ?)")
                .params(eventId, paymentId, messageKey, payload).update();
    }

    /** SKIP LOCKED lets several publishers share the backlog without sending each other's rows. */
    public List<Row> lockBacklog(int limit) {
        return jdbc.sql("""
                SELECT id, event_id, message_key, payload FROM outbox
                WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED""")
                .param(limit).query(Row.class).list();
    }

    public void markPublished(Collection<Long> ids) {
        jdbc.sql("UPDATE outbox SET published_at = now() WHERE id = ANY (?)")
                .param(ids.toArray(Long[]::new)).update();
    }
}
