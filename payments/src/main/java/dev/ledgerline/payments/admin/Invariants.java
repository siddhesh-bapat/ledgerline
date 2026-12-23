package dev.ledgerline.payments.admin;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Facts that must hold at every moment, whatever has crashed. Each query counts violations. */
@Component
public class Invariants {

    public record Check(String name, String description, long violations) {
        public boolean ok() {
            return violations == 0;
        }
    }

    private record Rule(String name, String description, String sql) {
    }

    private static final List<Rule> RULES = List.of(
            new Rule("ENTRIES_SUM_TO_ZERO", "Every ledger transaction has at least two entries and sums to zero", """
                    SELECT count(*) FROM (SELECT t.id FROM ledger_transactions t LEFT JOIN ledger_entries e ON e.transaction_id = t.id
                    GROUP BY t.id HAVING count(e.id) < 2 OR sum(e.amount_minor) <> 0) bad"""),
            new Rule("NO_DOUBLE_POSTING", "No payment is posted to the ledger twice", """
                    SELECT count(*) FROM (SELECT payment_id FROM ledger_transactions WHERE kind = 'PAYMENT'
                    GROUP BY payment_id HAVING count(*) > 1) bad"""),
            new Rule("SUCCEEDED_MEANS_POSTED", "A payment has succeeded exactly when its amount is in the ledger, on the right accounts", """
                    SELECT count(*) FROM payments p LEFT JOIN ledger_transactions t ON t.payment_id = p.id AND t.kind = 'PAYMENT'
                    WHERE (p.state = 'SUCCEEDED') <> (t.id IS NOT NULL)
                       OR (t.id IS NOT NULL AND 2 <> (SELECT count(*) FROM ledger_entries e WHERE e.transaction_id = t.id AND (
                            (e.account_id = p.source_account_id AND e.amount_minor = -p.amount_minor) OR
                            (e.account_id = p.destination_account_id AND e.amount_minor = p.amount_minor))))"""),
            new Rule("NO_OVERSPENDING", "No customer account has negative available funds", """
                    SELECT count(*) FROM accounts a WHERE a.type = 'CUSTOMER' AND
                    (SELECT coalesce(sum(amount_minor), 0) FROM ledger_entries WHERE account_id = a.id)
                    < (SELECT coalesce(sum(amount_minor), 0) FROM reservations WHERE account_id = a.id AND status = 'ACTIVE')"""),
            new Rule("RESERVATIONS_MATCH_STATE", "Funds stay reserved until a payment ends, and not after", """
                    SELECT count(*) FROM payments p LEFT JOIN reservations r ON r.payment_id = p.id
                    WHERE r.status IS DISTINCT FROM CASE p.state WHEN 'SUCCEEDED' THEN 'CONSUMED' WHEN 'FAILED' THEN 'RELEASED' ELSE 'ACTIVE' END"""),
            new Rule("HISTORY_MATCHES_STATE", "The last recorded state change matches the current state", """
                    SELECT count(*) FROM payments p WHERE p.state IS DISTINCT FROM
                    (SELECT new_state FROM payment_events e WHERE e.payment_id = p.id ORDER BY e.id DESC LIMIT 1)"""),
            new Rule("NO_LOST_PAYMENT", "Every accepted request has a payment, and its first event was written with it", """
                    SELECT count(*) FROM payments p WHERE NOT EXISTS (SELECT 1 FROM idempotency_keys k WHERE k.payment_id = p.id)
                    OR NOT EXISTS (SELECT 1 FROM outbox o WHERE o.payment_id = p.id)
                    OR NOT EXISTS (SELECT 1 FROM payment_events e WHERE e.payment_id = p.id AND e.old_state IS NULL)"""));

    private final JdbcClient jdbc;

    Invariants(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One snapshot for all checks, so a payment that settles meanwhile cannot look like a violation. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Check> check() {
        return RULES.stream().map(r -> new Check(r.name(), r.description(), jdbc.sql(r.sql()).query(Long.class).single())).toList();
    }
}
