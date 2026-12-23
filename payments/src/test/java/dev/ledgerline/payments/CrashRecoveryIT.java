package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledgerline.payments.crash.CrashPoints;
import dev.ledgerline.payments.support.ChildProcess;
import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Kills a real process before and after every commit, publish and bank call, starts a new one, and checks the books.
 * The process dies through Runtime.halt, so no finally block, shutdown hook or rollback runs.
 */
class CrashRecoveryIT {
    private TestSystem system;

    @BeforeEach
    void create() {
        system = TestSystem.withKafkaAndBank().with("ledgerline.demo.enabled", true);
    }

    @AfterEach
    void stop() {
        system.close();
    }

    /** Also pins down the state each crash leaves behind, so the table in DESIGN.md stays true. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            // crash point,                        state left,  bank transfers left
            CrashPoints.PUBLISHER_BEFORE_SEND +       ", PENDING,    0",
            CrashPoints.PUBLISHER_AFTER_SEND +        ", PENDING,    0",
            CrashPoints.PUBLISHER_AFTER_COMMIT +      ", PENDING,    0",
            CrashPoints.WORKER_BEFORE_CLAIM_COMMIT +  ", PENDING,    0",
            CrashPoints.WORKER_AFTER_CLAIM_COMMIT +   ", PROCESSING, 0",
            CrashPoints.WORKER_AFTER_BANK_CALL +      ", PROCESSING, 1",
            CrashPoints.WORKER_BEFORE_RESULT_COMMIT + ", PROCESSING, 1",
            CrashPoints.WORKER_AFTER_RESULT_COMMIT +  ", SUCCEEDED,  1"})
    void paymentSurvivesACrash(String point, String stateLeft, long transfersLeft) {
        ConfigurableApplicationContext app = system.start("api");
        Http api = TestSystem.client(app);
        UUID from = api.account(1000), to = api.account(0);
        boolean publisher = point.startsWith("publisher");
        if (!publisher) system.start("publisher");
        system.arm(point);
        ChildProcess victim = system.startProcess(publisher ? "publisher" : "worker");

        UUID id = api.pay(from, to, 300).id();
        victim.awaitCrash();

        assertThat(system.state(id)).isEqualTo(stateLeft);
        assertThat(system.bankDb.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(transfersLeft);
        assertThat(api.get("/accounts/" + from).json().get("availableMinor").asLong()).as("never spendable twice").isEqualTo(700);

        system.start("publisher", "worker", "jobs");
        system.awaitState(id, "SUCCEEDED");
        assertThat(api.get("/accounts/" + from).json().get("balanceMinor").asLong()).isEqualTo(700);
        assertThat(api.get("/accounts/" + to).json().get("balanceMinor").asLong()).isEqualTo(300);
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    /** The client cannot tell these two crashes apart. Retrying with the same key is right in both. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({CrashPoints.API_BEFORE_COMMIT + ", 0", CrashPoints.API_AFTER_COMMIT + ", 1"})
    void clientRetriesAfterTheApiDies(String point, long paymentsLeft) {
        ConfigurableApplicationContext app = system.start("api");
        Http api = TestSystem.client(app);
        UUID from = api.account(1000), to = api.account(0);
        int port = freePort();
        ChildProcess victim = system.with("server.port", port).startProcess("api");
        Http doomed = new Http("http://localhost:" + port, Http.CLIENT_KEY);
        awaitUp(doomed, victim);
        system.arm(point);
        pause(600);  // until the process has noticed the armed crash point

        assertThatThrownBy(() -> doomed.pay(from, to, 300, "client-retry")).isInstanceOf(UncheckedIOException.class);
        victim.awaitCrash();
        assertThat(system.count("payments")).isEqualTo(paymentsLeft);

        UUID id = api.pay(from, to, 300, "client-retry").id();
        assertThat(system.count("payments")).isEqualTo(1);
        system.with("server.port", 0).start("publisher", "worker", "jobs");
        system.awaitState(id, "SUCCEEDED");
        system.assertNothingLostOrDoubled(app, List.of(id));
    }

    private static int freePort() {
        try (var s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        } catch (java.io.IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void awaitUp(Http api, ChildProcess process) {
        for (int i = 0; i < 300 && process.isAlive(); i++) {
            try {
                api.get("/payments");
                return;
            } catch (UncheckedIOException e) {
                pause(200);
            }
        }
        throw new AssertionError("API process did not start");
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
