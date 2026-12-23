package dev.ledgerline.payments.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BackoffTest {
    private final Backoff backoff = new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(60));

    @ParameterizedTest
    @CsvSource({"1, 500, 1000", "2, 1000, 2000", "4, 4000, 8000", "7, 30000, 60000", "1000, 30000, 60000"})
    void doublesUpToTheCapWithJitter(int attempt, long min, long max) {
        Set<Duration> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            Duration d = backoff.delay(attempt);
            assertThat(d.toMillis()).isBetween(min, max);
            seen.add(d);
        }
        assertThat(seen).as("jitter spreads retries out").hasSizeGreaterThan(50);
    }
}
