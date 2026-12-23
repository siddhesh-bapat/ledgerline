package dev.ledgerline.payments.store;

import dev.ledgerline.payments.domain.Account;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AccountStore {

    /** Balance and reservations come from one statement, so they always belong to the same snapshot. */
    private static final String SELECT = """
            SELECT a.id, a.type, a.label, a.currency, a.created_at, b.balance AS balance_minor,
                   b.balance - (SELECT coalesce(sum(r.amount_minor), 0)::bigint FROM reservations r
                                WHERE r.account_id = a.id AND r.status = 'ACTIVE') AS available_minor
            FROM accounts a
            CROSS JOIN LATERAL (SELECT coalesce(sum(e.amount_minor), 0)::bigint AS balance
                                FROM ledger_entries e WHERE e.account_id = a.id) b
            """;

    private final JdbcClient jdbc;

    AccountStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID create(String label, String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO accounts (id, type, label, currency) VALUES (?, 'CUSTOMER', ?, ?)")
                .params(id, label, currency).update();
        return id;
    }

    public Optional<Account> find(UUID id) {
        return jdbc.sql(SELECT + "WHERE a.id = ?").param(id).query(Account.class).optional();
    }

    public List<Account> list(int limit) {
        return jdbc.sql(SELECT + "WHERE a.type = 'CUSTOMER' ORDER BY a.created_at DESC, a.id LIMIT ?")
                .param(limit).query(Account.class).list();
    }

    /**
     * Serialises spending from one account. NO KEY UPDATE rather than UPDATE, because inserting a ledger
     * entry takes a KEY SHARE lock on its account and must not wait for a payment being accepted.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForSpending(UUID id) {
        jdbc.sql("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE").param(id).query(UUID.class).optional();
    }
}
