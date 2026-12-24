package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.ledgerline.payments.support.Containers;
import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;

/** The bank, Kafka and the messages misbehave. The processes themselves stay up: see CrashRecoveryIT for the rest. */
class FailureIT {
    private TestSystem system;
    private ConfigurableApplicationContext app;
    private Http api;
    private Http admin;

    @BeforeEach
    void create() {
        system = TestSystem.withKafkaAndBank();
    }

    private void start() {
        app = system.start("api", "publisher", "worker", "jobs");
        api = TestSystem.client(app);
        admin = api.as(Http.ADMIN_KEY);
    }

    @AfterEach
    void stop() {
        system.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ERROR_BEFORE_APPLY", "ERROR_AFTER_APPLY", "TIMEOUT_NEVER_APPLIED", "TIMEOUT_APPLIED_LATE",
            "TIMEOUT_AFTER_APPLY"})
    void unclearAnswerIsResolvedWithoutDoubleCharging(String fault) {
        start();
        UUID from = api.account(1000), to = api.account(0);
        system.nextBankFault(fault);
        UUID id = api.pay(from, to, 300).id();

        system.awaitState(id, "SUCCEEDED");

        assertThat(events(id)).containsExactly("PENDING", "PROCESSING", "UNKNOWN", "SUCCEEDED");
        assertThat(api.get("/accounts/" + to).json().get("balanceMinor").asLong()).isEqualTo(300);
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @Test
    void unreachableBankEndsInReviewAndAnAdminDecides() {
        system.with("ledgerline.worker.max-attempts", 3);
        start();
        system.bankFaults(1, 1, "{\"ERROR_BEFORE_APPLY\":1.0}");
        UUID from = api.account(1000), to = api.account(0);
        UUID first = api.pay(from, to, 300).id();
        UUID second = api.pay(from, to, 200).id();
        system.awaitState(first, "NEEDS_REVIEW");
        system.awaitState(second, "NEEDS_REVIEW");
        assertThat(api.get("/accounts/" + from).json().get("availableMinor").asLong()).as("still reserved").isEqualTo(500);
        assertThat(attempts(first)).isEqualTo(3);

        assertThat(resolve(first, "SUCCEEDED", " ").status()).as("a reason is required").isEqualTo(400);
        assertThat(resolve(first, "PENDING", "x").status()).isEqualTo(400);
        assertThat(resolve(first, "SUCCEEDED", "Bank confirmed by phone").status()).isEqualTo(200);
        assertThat(resolve(second, "FAILED", "Bank never got it").status()).isEqualTo(200);
        assertThat(resolve(first, "FAILED", "changed my mind").code()).isEqualTo("NOT_IN_REVIEW");

        var source = api.get("/accounts/" + from).json();
        assertThat(source.get("balanceMinor").asLong()).isEqualTo(700);
        assertThat(source.get("availableMinor").asLong()).isEqualTo(700);
        var last = api.get("/payments/" + first + "/history").json().get("events").get(4);
        assertThat(last.get("actor").asString()).isEqualTo("admin");
        assertThat(last.get("reason").asString()).isEqualTo("Bank confirmed by phone");
        assertThat(admin.get("/admin/invariants").json().get("ok").asBoolean()).isTrue();
    }

    @Test
    void poisonMessageIsParkedAndTheQueueKeepsMoving() throws Exception {
        start();
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = app.getBean(KafkaTemplate.class);
        List<String> poison = List.of("not json", "{}", "[]", "null", "{\"paymentId\":\"nope\"}", "nul \0 byte",
                "{\"paymentId\":\"" + UUID.randomUUID() + "\"}");
        for (String p : poison) kafka.send(system.topic, "k", p).get();
        kafka.send(system.topic, "k", null).get();

        UUID id = api.pay(api.account(100), api.account(0), 10).id();
        system.awaitState(id, "SUCCEEDED");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(system.count("dead_letters")).isEqualTo(poison.size() + 1));

        var letter = admin.get("/admin/dead-letters").json().get("deadLetters").get(0);
        assertThat(system.db.sql("SELECT DISTINCT error FROM dead_letters").query(String.class).list()).containsExactlyInAnyOrder(
                "PoisonMessageException: Message is not a payment request",
                "PoisonMessageException: Message names a payment that does not exist");
        String replay = "/admin/dead-letters/" + letter.get("id").asLong() + "/replay";
        assertThat(admin.post(replay, null, "").status()).isEqualTo(202);
        assertThat(admin.post(replay, null, "").code()).isEqualTo("ALREADY_REPLAYED");
        // Still poison, so it comes back as a new dead letter instead of disappearing.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(system.count("dead_letters")).isEqualTo(poison.size() + 2));
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @Test
    void deadLetteredPaymentWaitsForReplayAndThenCompletesOnce() {
        start();
        UUID from = api.account(1000), to = api.account(0);
        // A fault in our own code or schema, not in the bank: writing the ledger fails every time.
        system.db.sql("ALTER TABLE ledger_transactions ADD CONSTRAINT broken CHECK (kind <> 'PAYMENT')").update();
        UUID id = api.pay(from, to, 300).id();
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(system.count("dead_letters WHERE payment_id = '" + id + "'")).isEqualTo(1));
        await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(7)).untilAsserted(() ->
                assertThat(system.count("dead_letters")).as("the sweeper leaves it parked").isEqualTo(1));
        assertThat(state(id)).isEqualTo("PROCESSING");

        system.db.sql("ALTER TABLE ledger_transactions DROP CONSTRAINT broken").update();
        long letter = system.db.sql("SELECT id FROM dead_letters").query(Long.class).single();
        admin.post("/admin/dead-letters/" + letter + "/replay", null, "");

        system.awaitState(id, "SUCCEEDED");
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @Test
    void sweeperRecoversAPaymentWhoseMessageKafkaLost() {
        // Without a publisher running, mark the row as published although nothing was sent.
        var apiOnly = system.start("api");
        api = TestSystem.client(apiOnly);
        UUID id = api.pay(api.account(100), api.account(0), 10).id();
        system.db.sql("UPDATE outbox SET published_at = now()").update();
        app = system.start("publisher", "worker", "jobs");
        system.awaitState(id, "SUCCEEDED");
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @Test
    void paymentsAreAcceptedWhileKafkaIsDownAndCompleteLater() {
        start();
        UUID from = api.account(1000), to = api.account(0);
        List<UUID> accepted = new ArrayList<>();
        var docker = Containers.kafkaContainer().getDockerClient();
        String kafka = Containers.kafkaContainer().getContainerId();
        docker.pauseContainerCmd(kafka).exec();
        try {
            for (int i = 0; i < 10; i++) accepted.add(api.pay(from, to, 10).id());
            assertThat(system.count("payments WHERE state = 'PENDING'")).isEqualTo(10);
        } finally {
            docker.unpauseContainerCmd(kafka).exec();
        }
        system.awaitAllFinal();
        system.assertNothingLostOrDoubled(app, accepted);
    }

    @Test
    void databaseOutageDoesNotDeadLetterAnything() {
        start();
        UUID from = api.account(1000), to = api.account(0);
        system.bankFaults(1, 0, "{}");
        List<UUID> accepted = new ArrayList<>();
        for (int round = 0; round < 5; round++) {
            for (int i = 0; i < 10; i++) accepted.add(payUntilAccepted(from, to));
            // Cut every connection of this installation while the workers are busy.
            system.db.sql("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity "
                    + "WHERE datname = current_database() AND pid <> pg_backend_pid()").query(Long.class).single();
            await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        }
        system.awaitAllFinal();
        assertThat(system.count("payments")).as("retries created no extra payments").isEqualTo(accepted.size());
        assertThat(system.count("dead_letters")).isZero();
        system.assertNothingLostOrDoubled(app, accepted);
    }

    /** What a well-behaved client does: on 503, repeat the request with the same key. */
    private UUID payUntilAccepted(UUID from, UUID to) {
        String key = UUID.randomUUID().toString();
        for (int attempt = 0; attempt < 50; attempt++) {
            var reply = api.pay(from, to, 1, key);
            if (reply.status() == 202) return reply.id();
            assertThat(reply.status()).as(reply.text()).isEqualTo(503);
        }
        throw new AssertionError("never accepted");
    }

    private Http.Reply resolve(UUID id, String outcome, String reason) {
        return admin.post("/admin/payments/" + id + "/resolve", null,
                "{\"outcome\":\"" + outcome + "\",\"reason\":\"" + reason + "\"}");
    }

    private String state(UUID id) {
        return system.state(id);
    }

    private int attempts(UUID id) {
        return system.db.sql("SELECT attempt_count FROM payments WHERE id = ?").param(id).query(Integer.class).single();
    }

    private List<String> events(UUID id) {
        return system.db.sql("SELECT new_state FROM payment_events WHERE payment_id = ? ORDER BY id").param(id)
                .query(String.class).list();
    }
}
