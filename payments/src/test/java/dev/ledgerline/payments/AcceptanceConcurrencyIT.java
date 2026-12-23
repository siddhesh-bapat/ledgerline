package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class AcceptanceConcurrencyIT {
    private static TestSystem system;
    private static Http api;
    /** A second API process on the same database, to prove nothing relies on in-memory locks. */
    private static Http api2;

    @BeforeAll
    static void start() {
        system = new TestSystem();
        api = system.startApi();
        api2 = system.startApi();
    }

    @AfterAll
    static void stop() {
        system.close();
    }

    @RepeatedTest(5)
    void simultaneousRequestsWithOneKeyCreateOnePayment() throws Exception {
        UUID from = api.account(10_000), to = api.account(0);
        String key = UUID.randomUUID().toString();

        var replies = together(20, i -> (i % 2 == 0 ? api : api2).pay(from, to, 100, key));

        assertThat(replies).allSatisfy(r -> assertThat(r.status()).isEqualTo(202));
        assertThat(replies).extracting(Http.Reply::text).containsOnly(replies.getFirst().text());
        assertThat(replies.stream().filter(r -> r.headers().firstValue("Idempotent-Replay").isEmpty())).hasSize(1);
        assertThat(system.count("payments WHERE source_account_id = '" + from + "'")).isEqualTo(1);
        assertThat(system.count("reservations WHERE account_id = '" + from + "'")).isEqualTo(1);
        assertThat(system.count("outbox o JOIN payments p ON p.id = o.payment_id WHERE p.source_account_id = '" + from + "'"))
                .isEqualTo(1);
    }

    @RepeatedTest(5)
    void competingPaymentsCannotSpendTheSameFunds() throws Exception {
        UUID from = api.account(1000), to = api.account(0);

        // Twenty payments of 300 compete for 1000, so exactly three fit.
        var replies = together(20, i -> (i % 2 == 0 ? api : api2).pay(from, to, 300));

        assertThat(replies.stream().filter(r -> r.status() == 202)).hasSize(3);
        assertThat(replies.stream().filter(r -> r.status() == 422))
                .hasSize(17).allSatisfy(r -> assertThat(r.code()).isEqualTo("INSUFFICIENT_FUNDS"));
        assertThat(api.get("/accounts/" + from).json().get("availableMinor").asLong()).isEqualTo(100);
    }

    @Test
    void oppositePaymentsDoNotDeadlock() throws Exception {
        UUID a = api.account(100_000), b = api.account(100_000);
        var replies = together(40, i -> i % 2 == 0 ? api.pay(a, b, 1) : api2.pay(b, a, 1));
        assertThat(replies).allSatisfy(r -> assertThat(r.status()).isEqualTo(202));
    }

    interface Call {
        Http.Reply run(int i);
    }

    private static List<Http.Reply> together(int n, Call call) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Http.Reply>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int index = i;
                Callable<Http.Reply> task = () -> {
                    go.await();
                    return call.run(index);
                };
                futures.add(pool.submit(task));
            }
            go.countDown();
            List<Http.Reply> replies = new ArrayList<>();
            for (var f : futures) replies.add(f.get());
            return replies;
        }
    }
}
