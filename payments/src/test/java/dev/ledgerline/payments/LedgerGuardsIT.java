package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.payments.support.Containers;
import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Goes around the application with raw SQL, to prove the database itself protects the books. */
class LedgerGuardsIT {
    private static TestSystem system;
    private static Http api;
    private static UUID account;

    @BeforeAll
    static void start() {
        system = new TestSystem();
        api = system.startApi();
        account = api.account(1000);
    }

    @AfterAll
    static void stop() {
        system.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ledger_entries SET amount_minor = amount_minor * 2",
            "DELETE FROM ledger_entries",
            "TRUNCATE ledger_entries",
            "UPDATE ledger_transactions SET description = 'x'",
            "DELETE FROM ledger_transactions",
            "UPDATE payment_events SET reason = 'x'",
            "DELETE FROM payment_events"})
    void ledgerAndHistoryAreAppendOnly(String sql) {
        assertThatThrownBy(() -> run(sql)).hasMessageContaining("append-only");
    }

    @Test
    void unbalancedTransactionCannotCommit() {
        UUID tx = UUID.randomUUID();
        assertThatThrownBy(() -> run(transaction(tx), entry(tx, account, 500), entry(tx, funding(), -499)))
                .hasMessageContaining("unbalanced");
        assertThat(system.count("ledger_transactions WHERE id = '" + tx + "'")).isZero();
    }

    @Test
    void transactionWithoutEntriesCannotCommit() {
        assertThatThrownBy(() -> run(transaction(UUID.randomUUID()))).hasMessageContaining("unbalanced");
    }

    @Test
    void entriesCannotBeAddedToACommittedTransaction() {
        UUID tx = system.db.sql("SELECT id FROM ledger_transactions LIMIT 1").query(UUID.class).single();
        assertThatThrownBy(() -> run(entry(tx, account, 500), entry(tx, funding(), -500))).hasMessageContaining("is closed");
    }

    @Test
    void paymentCannotBePostedTwice() throws SQLException {
        UUID payment = api.pay(account, api.account(0), 10).id();
        String[] posting = posting(payment);
        run(posting);
        assertThatThrownBy(() -> run(posting(payment))).hasMessageContaining("ledger_one_posting_per_payment");
    }

    private static String[] posting(UUID payment) {
        UUID tx = UUID.randomUUID();
        return new String[] {"INSERT INTO ledger_transactions (id, kind, payment_id, description) VALUES ('" + tx
                + "', 'PAYMENT', '" + payment + "', 'test')", entry(tx, account, -10), entry(tx, funding(), 10)};
    }

    private static String transaction(UUID id) {
        return "INSERT INTO ledger_transactions (id, kind, description) VALUES ('" + id + "', 'CORRECTION', 'test')";
    }

    private static String entry(UUID tx, UUID account, long amount) {
        return "INSERT INTO ledger_entries (transaction_id, account_id, amount_minor, currency) VALUES ('" + tx + "', '"
                + account + "', " + amount + ", 'USD')";
    }

    private static UUID funding() {
        return UUID.fromString("00000000-0000-0000-0000-000000000001");
    }

    private static void run(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(system.databaseUrl, Containers.user(), Containers.password())) {
            c.setAutoCommit(false);
            try (var s = c.createStatement()) {
                for (String sql : statements) s.execute(sql);
            }
            c.commit();
        }
    }
}
