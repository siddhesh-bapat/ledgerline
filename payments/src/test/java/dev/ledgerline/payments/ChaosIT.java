package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.ChildProcess;
import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;

/** Everything goes wrong together: faulty bank, impatient clients, and processes killed at random moments. */
class ChaosIT {
    private static final int PAYMENTS = 400;
    private static final int KILLS = 5;

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 20261223})
    void booksStayCorrect(long seed) throws Exception {
        try (TestSystem system = TestSystem.withKafkaAndBank().with("ledgerline.worker.max-attempts", 30)) {
            ConfigurableApplicationContext app = system.start("api", "jobs");
            Http api = TestSystem.client(app);
            List<UUID> accounts = new ArrayList<>();
            for (int i = 0; i < 6; i++) accounts.add(api.account(200_000));
            system.bankFaults(seed, 0.1, """
                    {"DECLINE":0.1,"ERROR_BEFORE_APPLY":0.05,"ERROR_AFTER_APPLY":0.05,"TIMEOUT_NEVER_APPLIED":0.03,
                     "TIMEOUT_APPLIED_LATE":0.03,"TIMEOUT_AFTER_APPLY":0.03,"DUPLICATE_DELIVERY":0.1}""");
            ChildProcess[] victims = {system.startProcess("publisher", "worker"), system.startProcess("publisher", "worker")};

            var accepted = new ConcurrentLinkedQueue<UUID>();
            try (var clients = Executors.newFixedThreadPool(8)) {
                for (int i = 0; i < PAYMENTS; i++) {
                    int n = i;
                    clients.submit(() -> {
                        Random r = new Random(seed * 31 + n);
                        UUID from = accounts.get(r.nextInt(6)), to = accounts.get((accounts.indexOf(from) + 1 + r.nextInt(5)) % 6);
                        long amount = 1 + r.nextInt(400);
                        String key = "chaos-" + n;
                        var first = api.pay(from, to, amount, key);
                        if (first.status() == 202) accepted.add(first.id());
                        if (r.nextInt(4) == 0) api.pay(from, to, amount, key);  // some clients send everything twice
                        Thread.sleep(r.nextInt(1_200));  // about 30 s in total, so every kill hits a busy system
                        return null;
                    });
                }
                Random killer = new Random(seed);
                for (int k = 0; k < KILLS; k++) {
                    int before = accepted.size();
                    Thread.sleep(3_000 + killer.nextInt(3_000));
                    int target = killer.nextInt(2);
                    victims[target].kill();
                    victims[target] = system.startProcess("publisher", "worker");
                    assertThat(accepted.size()).as("payments kept arriving around kill %d", k + 1).isGreaterThan(before);
                }
            }
            // The faults stay on: a backlog from the last kill must drain through a faulty bank too.
            Instant calm = Instant.now();
            system.awaitAllFinal();

            assertThat(accepted).as("nearly every payment was funded and accepted").hasSizeGreaterThan(PAYMENTS * 9 / 10);
            system.assertNothingLostOrDoubled(app, accepted);
            assertThat(system.count("payments WHERE state = 'FAILED'")).as("the faults were really on").isGreaterThan(PAYMENTS / 20);
            assertThat(system.count("dead_letters")).isZero();
            System.out.printf("CHAOS seed=%d accepted=%d succeeded=%d failed=%d passed through UNKNOWN=%d retried=%d drained in %ds%n",
                    seed, accepted.size(), system.count("payments WHERE state = 'SUCCEEDED'"),
                    system.count("payments WHERE state = 'FAILED'"),
                    system.count("payment_events WHERE new_state = 'UNKNOWN'"),
                    system.count("payments WHERE attempt_count > 1"), Duration.between(calm, Instant.now()).toSeconds());
        }
    }
}
