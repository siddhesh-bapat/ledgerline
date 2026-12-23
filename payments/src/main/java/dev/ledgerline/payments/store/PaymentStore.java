package dev.ledgerline.payments.store;

import dev.ledgerline.payments.domain.IllegalTransitionException;
import dev.ledgerline.payments.domain.Payment;
import dev.ledgerline.payments.domain.PaymentEvent;
import dev.ledgerline.payments.domain.PaymentState;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PaymentStore {

    private static final String SELECT = """
            SELECT id, source_account_id, destination_account_id, amount_minor, currency, state, version,
                   attempt_count, created_at, updated_at FROM payments
            """;

    private final JdbcClient jdbc;

    PaymentStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Payment> find(UUID id) {
        return jdbc.sql(SELECT + "WHERE id = ?").param(id).query(Payment.class).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Payment> findForUpdate(UUID id) {
        return jdbc.sql(SELECT + "WHERE id = ? FOR UPDATE").param(id).query(Payment.class).optional();
    }

    /** Newest first. {@code before} is the last payment of the previous page. */
    public List<Payment> list(PaymentState state, UUID before, int limit) {
        String sql = SELECT + "WHERE true"
                + (state == null ? "" : " AND state = :state")
                + (before == null ? "" : " AND (created_at, id) < (SELECT created_at, id FROM payments WHERE id = :before)")
                + " ORDER BY created_at DESC, id DESC LIMIT :limit";
        var query = jdbc.sql(sql).param("limit", limit);
        if (state != null) query = query.param("state", state.name());
        if (before != null) query = query.param("before", before);
        return query.query(Payment.class).list();
    }

    public List<PaymentEvent> history(UUID id) {
        return jdbc.sql("SELECT old_state, new_state, reason, actor, created_at AS at FROM payment_events "
                + "WHERE payment_id = ? ORDER BY id").param(id).query(PaymentEvent.class).list();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void insert(UUID id, String clientId, UUID source, UUID destination, long amountMinor, String currency,
                       Duration sweepAfter) {
        jdbc.sql("""
                INSERT INTO payments (id, client_id, source_account_id, destination_account_id, amount_minor,
                                      currency, state, next_attempt_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', now() + ? * interval '1 millisecond')""")
                .params(id, clientId, source, destination, amountMinor, currency, sweepAfter.toMillis()).update();
        jdbc.sql("INSERT INTO reservations (payment_id, account_id, amount_minor, status) VALUES (?, ?, ?, 'ACTIVE')")
                .params(id, source, amountMinor).update();
        addEvent(id, null, PaymentState.PENDING, "Accepted and funds reserved", "api");
    }

    /**
     * Moves a payment to a new state if nobody else changed it since {@code seen} was read.
     *
     * @param retryAfter when the sweeper should look again; required for automatic states, null for the rest
     * @return the updated payment, or empty if another worker got there first
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Payment> transition(Payment seen, PaymentState to, Duration retryAfter, String reason, String actor) {
        if (!seen.state().canBecome(to)) throw new IllegalTransitionException(seen.state(), to);
        int attempts = to == PaymentState.PROCESSING ? 1 : 0;
        int updated = jdbc.sql("""
                UPDATE payments SET state = ?, version = version + 1, attempt_count = attempt_count + ?,
                                    next_attempt_at = now() + CAST(? AS bigint) * interval '1 millisecond', updated_at = now()
                WHERE id = ? AND version = ? AND state = ?""")
                .params(to.name(), attempts, retryAfter == null ? null : retryAfter.toMillis(),
                        seen.id(), seen.version(), seen.state().name()).update();
        if (updated == 0) return Optional.empty();
        addEvent(seen.id(), seen.state(), to, reason, actor);
        return find(seen.id());
    }

    /** Records another attempt without a state change. Bumping the version makes any older worker's write fail. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Payment startAnotherAttempt(Payment locked, Duration sweepAfter) {
        jdbc.sql("""
                UPDATE payments SET version = version + 1, attempt_count = attempt_count + 1,
                                    next_attempt_at = now() + CAST(? AS bigint) * interval '1 millisecond', updated_at = now() WHERE id = ?""")
                .params(sweepAfter.toMillis(), locked.id()).update();
        return find(locked.id()).orElseThrow();
    }

    /** Schedules the next look at a payment that is still UNKNOWN. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean retryLater(Payment seen, Duration delay) {
        return jdbc.sql("UPDATE payments SET next_attempt_at = now() + CAST(? AS bigint) * interval '1 millisecond', version = version + 1, updated_at = now() "
                        + "WHERE id = ? AND version = ?")
                .params(delay.toMillis(), seen.id(), seen.version()).update() == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void closeReservation(UUID paymentId, String status) {
        int updated = jdbc.sql("UPDATE reservations SET status = ?, updated_at = now() "
                + "WHERE payment_id = ? AND status = 'ACTIVE'").params(status, paymentId).update();
        if (updated != 1) throw new IllegalStateException("No active reservation for payment " + paymentId);
    }

    private void addEvent(UUID id, PaymentState from, PaymentState to, String reason, String actor) {
        jdbc.sql("INSERT INTO payment_events (payment_id, old_state, new_state, reason, actor) VALUES (?, ?, ?, ?, ?)")
                .params(id, from == null ? null : from.name(), to.name(), reason, actor).update();
    }
}
