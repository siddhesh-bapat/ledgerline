package dev.ledgerline.payments.worker;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Exponential backoff with jitter: a random delay between half and all of min(max, base * 2^(attempt-1)). */
record Backoff(Duration base, Duration max) {
    Duration delay(int attempt) {
        long ceiling = Math.min(max.toMillis(), base.toMillis() << Math.clamp(attempt - 1L, 0, 20));
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1));
    }
}
