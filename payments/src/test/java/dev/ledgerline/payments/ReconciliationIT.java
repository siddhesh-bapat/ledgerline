package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ReconciliationIT {
    private TestSystem system;
    private Http api;
    private Http admin;
    private final List<UUID> payments = new ArrayList<>();

    @BeforeEach
    void start() {
        system = TestSystem.withKafkaAndBank();
        api = TestSystem.client(system.start("api", "publisher", "worker", "jobs"));
        admin = api.as(Http.ADMIN_KEY);
        UUID from = api.account(1000), to = api.account(0);
        for (int i = 0; i < 5; i++) payments.add(api.pay(from, to, 100).id());
        system.awaitAllFinal();
    }

    @AfterEach
    void stop() {
        system.close();
    }

    @Test
    void matchingBooksHaveNoMismatches() {
        var run = reconcile(0);
        assertThat(run.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(run.get("paymentsChecked").asLong()).isEqualTo(5);
        assertThat(run.get("transfersChecked").asLong()).isEqualTo(5);
        assertThat(run.get("mismatchCount").asLong()).isZero();
        assertThat(system.count("bank_statement_lines")).as("staging is emptied").isZero();
    }

    @Test
    void findsEveryKindOfMismatchAndChangesNothing() {
        plant("ONLY_IN_LEDGER", payments.get(0));
        plant("DIFFERENT_AMOUNT", payments.get(1));
        plant("DIFFERENT_OUTCOME", payments.get(2));
        String foreign = system.bankAdmin().post("/admin/mismatches", null, "{\"kind\":\"ONLY_AT_BANK\"}").json().get("key").asString();
        String before = books();

        assertThat(reconcile(0).get("mismatchCount").asLong()).isEqualTo(4);

        List<String> found = new ArrayList<>();
        for (JsonNode m : admin.get("/admin/mismatches").json().get("mismatches")) {
            found.add(m.get("kind").asString() + " " + m.get("transferKey").asString());
        }
        assertThat(found).containsExactlyInAnyOrder("ONLY_IN_LEDGER " + payments.get(0), "DIFFERENT_AMOUNT " + payments.get(1),
                "DIFFERENT_OUTCOME " + payments.get(2), "ONLY_AT_BANK " + foreign);
        assertThat(books()).isEqualTo(before);
    }

    @Test
    void bankMovedMoneyForAPaymentWeCallFailed() {
        system.nextBankFault("DECLINE");
        UUID id = api.pay(api.account(50), api.account(0), 50).id();
        system.awaitState(id, "FAILED");
        system.bankDb.sql("UPDATE transfers SET status = 'APPROVED' WHERE idempotency_key = ?").param(id.toString()).update();
        reconcile(0);
        var m = admin.get("/admin/mismatches").json().get("mismatches");
        assertThat(m).hasSize(1);
        assertThat(m.get(0).get("kind").asString()).isEqualTo("DIFFERENT_OUTCOME");
    }

    @Test
    void recentChangesAreLeftAloneDuringTheGracePeriod() {
        plant("ONLY_IN_LEDGER", payments.get(0));
        assertThat(reconcile(3600).get("mismatchCount").asLong()).as("too recent to judge").isZero();
        assertThat(reconcile(0).get("mismatchCount").asLong()).isEqualTo(1);
    }

    @Test
    void exportLongerThanOnePageIsReadCompletely() {
        system.bankDb.sql("""
                INSERT INTO transfers (idempotency_key, reference, source, destination, amount_minor, currency, status, created_at)
                SELECT 'extra-' || n, gen_random_uuid(), 'a', 'b', 1, 'USD', 'APPROVED', now() - interval '1 day'
                FROM generate_series(1, 2500) n""").update();
        var run = reconcile(0);
        assertThat(run.get("transfersChecked").asLong()).isEqualTo(2505);
        assertThat(run.get("mismatchCount").asLong()).isEqualTo(2500);
    }

    private JsonNode reconcile(int grace) {
        var r = admin.post("/admin/reconciliation-runs?graceSeconds=" + grace, null, "");
        assertThat(r.status()).as(r.text()).isEqualTo(201);
        return r.json();
    }

    private void plant(String kind, UUID key) {
        assertThat(system.bankAdmin().post("/admin/mismatches", null,
                "{\"kind\":\"" + kind + "\",\"key\":\"" + key + "\"}").status()).isEqualTo(200);
    }

    private String books() {
        return system.db.sql("SELECT coalesce(string_agg(id || state || version, ',' ORDER BY id), '') FROM payments")
                .query(String.class).single() + system.count("ledger_entries");
    }
}
