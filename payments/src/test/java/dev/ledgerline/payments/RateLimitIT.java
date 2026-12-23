package dev.ledgerline.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledgerline.payments.support.Http;
import dev.ledgerline.payments.support.TestSystem;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

class RateLimitIT {

    @Test
    void limitsEachClientAcrossProcessesAndFailsOpenWithoutRedis() throws Exception {
        try (var redis = new GenericContainer<>("redis:8.12.2-alpine").withExposedPorts(6379); var system = new TestSystem()) {
            redis.start();
            system.with("spring.data.redis.host", redis.getHost()).with("spring.data.redis.port", redis.getMappedPort(6379));
            Http setup = system.startApi();  // limiter still off
            UUID from = setup.account(1000), to = setup.account(0);
            system.with("ledgerline.rate-limit.enabled", true)
                    .with("ledgerline.rate-limit.per-second", 1).with("ledgerline.rate-limit.burst", 5);
            Http one = system.startApi(), two = system.startApi();

            int limited = 0;
            for (int i = 0; i < 12; i++) {
                var reply = (i % 2 == 0 ? one : two).pay(from, to, 1);
                if (reply.status() != 202) {
                    limited++;
                    assertThat(reply.status()).isEqualTo(429);
                    assertThat(reply.code()).isEqualTo("RATE_LIMITED");
                    assertThat(reply.headers().firstValue("Retry-After")).contains("1");
                }
            }
            assertThat(limited).as("5 of burst, plus at most a few refilled meanwhile").isBetween(4, 7);
            assertThat(one.as(Http.OTHER_CLIENT_KEY).pay(from, to, 1).status()).as("another client").isEqualTo(202);
            assertThat(one.get("/payments").status()).as("reads are free").isEqualTo(200);
            Thread.sleep(1100);
            assertThat(one.pay(from, to, 1).status()).as("refilled").isEqualTo(202);

            // Frozen, not stopped: the worst case, where every call would run into a timeout.
            redis.getDockerClient().pauseContainerCmd(redis.getContainerId()).exec();
            Instant start = Instant.now();
            for (int i = 0; i < 20; i++) assertThat(one.pay(from, to, 1).status()).isEqualTo(202);
            assertThat(Duration.between(start, Instant.now())).as("only the first call waits for Redis").isLessThan(Duration.ofSeconds(2));

            redis.getDockerClient().unpauseContainerCmd(redis.getContainerId()).exec();
            Thread.sleep(2500);
            limited = 0;
            for (int i = 0; i < 12; i++) if (one.pay(from, to, 1).status() == 429) limited++;
            assertThat(limited).as("limiting resumes").isPositive();
        }
    }
}
