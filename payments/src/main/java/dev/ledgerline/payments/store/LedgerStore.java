package dev.ledgerline.payments.store;

import dev.ledgerline.payments.domain.Posting;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class LedgerStore {

    private final JdbcClient jdbc;

    LedgerStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(String kind, UUID paymentId, String description, Posting posting) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO ledger_transactions (id, kind, payment_id, description) VALUES (?, ?, ?, ?)")
                .params(id, kind, paymentId, description).update();
        for (Posting.Entry e : posting.entries()) {
            jdbc.sql("INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES (?, ?, ?, ?)")
                    .params(id, e.accountId(), e.amountMinor(), posting.currency()).update();
        }
        return id;
    }
}
