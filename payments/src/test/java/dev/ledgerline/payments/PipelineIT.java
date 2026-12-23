package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import dev.ledgerline.payments.worker.PaymentProcessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;

/** The normal path, plus every kind of duplicate. */
class PipelineIT {
    private static TestSystem system;
    private static ConfigurableApplicationContext app;
    private static ConfigurableApplicationContext secondWorker;
    private static Http api;

    @BeforeAll
    static void start() {
        system = TestSystem.withKafkaAndBank();
        app = system.start("api", "publisher", "worker", "jobs");
        secondWorker = system.start("worker");
        api = TestSystem.client(app);
    }

    @AfterAll
    static void stop() {
        system.close();
    }

    @Test
    void paymentCompletesEndToEnd() {
        UUID from = api.account(1000), to = api.account(0);
        UUID id = api.pay(from, to, 300).id();

        system.awaitState(id, "SUCCEEDED");

        var source = api.get("/accounts/" + from).json();
        assertThat(source.get("balanceMinor").asLong()).isEqualTo(700);
        assertThat(source.get("availableMinor").asLong()).isEqualTo(700);
        assertThat(api.get("/accounts/" + to).json().get("availableMinor").asLong()).isEqualTo(300);
        assertThat(states(id)).containsExactly("PENDING", "PROCESSING", "SUCCEEDED");
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @Test
    void declinedPaymentFailsOnceAndReleasesTheFunds() {
        UUID from = api.account(1000), to = api.account(0);
        system.nextBankFault("DECLINE");
        UUID id = api.pay(from, to, 300).id();

        system.awaitState(id, "FAILED");

        assertThat(api.get("/accounts/" + from).json().get("availableMinor").asLong()).isEqualTo(1000);
        assertThat(bankRequests(id)).as("a decline is not retried").isEqualTo(1);
        assertThat(states(id)).containsExactly("PENDING", "PROCESSING", "FAILED");
    }

    @Test
    void redeliveredMessagesAreHarmless() throws Exception {
        UUID from = api.account(1000), to = api.account(0);
        UUID id = api.pay(from, to, 300).id();
        String message = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + id + "\"}";
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = app.getBean(KafkaTemplate.class);
        // Different keys on purpose: the copies land on different partitions and so on different workers.
        for (int i = 0; i < 20; i++) kafka.send(system.topic, "copy-" + i, message).get();

        system.awaitState(id, "SUCCEEDED");
        awaitQueueDrained();

        assertThat(api.get("/accounts/" + to).json().get("balanceMinor").asLong()).isEqualTo(300);
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    @RepeatedTest(5)
    void twoWorkersOnOnePaymentPostItOnce() {
        UUID from = api.account(1000), to = api.account(0);
        // Slow enough that all workers are inside the bank call together.
        var r = system.bankAdmin().put("/admin/faults", "{\"seed\":1,\"latencyMinMs\":100,\"latencyMaxMs\":200,\"hangMs\":0,\"lookupErrorRate\":0,\"rates\":{}}");
        assertThat(r.status()).isEqualTo(200);
        UUID id = api.pay(from, to, 300).id();
        List<CompletableFuture<Void>> workers = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            var processor = (i % 2 == 0 ? app : secondWorker).getBean(PaymentProcessor.class);
            workers.add(CompletableFuture.runAsync(() -> processor.process(id)));
        }
        workers.forEach(CompletableFuture::join);

        system.awaitState(id, "SUCCEEDED");
        assertThat(system.count("ledger_transactions WHERE payment_id = '" + id + "'")).isEqualTo(1);
        assertThat(states(id)).as("each state is entered once").doesNotHaveDuplicates();
        system.assertNothingLostOrDoubled(app, List.of(id));
        system.bankFaults(1, 0, "{}");
    }

    @Test
    void requestDeliveredTwiceByTheNetworkMovesMoneyOnce() {
        UUID from = api.account(1000), to = api.account(0);
        system.nextBankFault("DUPLICATE_DELIVERY");
        UUID id = api.pay(from, to, 300).id();
        system.awaitState(id, "SUCCEEDED");
        assertThat(bankRequests(id)).isEqualTo(2);
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    private static int bankRequests(UUID id) {
        return system.bankDb.sql("SELECT request_count FROM transfers WHERE idempotency_key = ?").param(id.toString())
                .query(Integer.class).single();
    }

    private static List<String> states(UUID id) {
        return system.db.sql("SELECT new_state FROM payment_events WHERE payment_id = ? ORDER BY id").param(id)
                .query(String.class).list();
    }

    /** Sends a marker payment through and gives the copies time to be consumed. */
    private static void awaitQueueDrained() {
        UUID marker = api.pay(api.account(10), api.account(0), 1).id();
        system.awaitState(marker, "SUCCEEDED");
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).until(() -> true);
    }
}
