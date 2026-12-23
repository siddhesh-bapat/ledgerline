package dev.ledgerline.bank;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Map;
import java.util.Random;
import org.springframework.stereotype.Component;

/**
 * Decides what goes wrong with each request.
 *
 * <p>The n-th transfer request after a reset gets a decision computed only from the seed and n, so replaying a
 * seed replays the same sequence of faults. With concurrent callers, which payment is n-th can still differ.
 */
@Component
public class FaultPlan {

    /** @param rates probability of each fault, from 0 to 1, summing to at most 1 */
    public record Settings(long seed, int latencyMinMs, int latencyMaxMs, int hangMs, double lookupErrorRate,
                           Map<Fault, Double> rates) {
        public Settings {
            rates = rates == null || rates.isEmpty() ? Map.of() : Map.copyOf(new EnumMap<>(rates));
            if (latencyMinMs < 0 || latencyMaxMs < latencyMinMs || latencyMaxMs > 60_000 || hangMs < 0 || hangMs > 60_000) {
                throw new IllegalArgumentException("Latencies must be ordered and between 0 and 60000 ms");
            }
            double sum = 0;
            for (double r : rates.values()) {
                if (!(r >= 0)) throw new IllegalArgumentException("Rates cannot be negative");
                sum += r;
            }
            if (sum > 1.000001 || !(lookupErrorRate >= 0 && lookupErrorRate <= 1)) {
                throw new IllegalArgumentException("Rates must sum to at most 1");
            }
        }

        static Settings healthy() {
            return new Settings(1, 20, 80, 4000, 0, Map.of());
        }
    }

    /** @param fault null if the request should work normally */
    public record Decision(Fault fault, int latencyMs, int hangMs) {
    }

    private Settings settings = Settings.healthy();
    private final Deque<Fault> forced = new ArrayDeque<>();
    private long requests;
    private long lookups;

    public synchronized Settings settings() {
        return settings;
    }

    public synchronized void reset(Settings next) {
        settings = next;
        forced.clear();
        requests = 0;
        lookups = 0;
    }

    /** The next {@code count} transfer requests fail this way, whatever the rates say. */
    public synchronized void force(Fault fault, int count) {
        for (int i = 0; i < count; i++) forced.add(fault);
    }

    public synchronized Decision nextTransfer() {
        Random random = random(++requests);
        int latency = settings.latencyMinMs() + random.nextInt(settings.latencyMaxMs() - settings.latencyMinMs() + 1);
        double roll = random.nextDouble();
        Fault fault = forced.poll();
        if (fault == null) {
            for (Fault candidate : Fault.values()) {
                roll -= settings.rates().getOrDefault(candidate, 0.0);
                if (roll < 0) {
                    fault = candidate;
                    break;
                }
            }
        }
        return new Decision(fault, latency, settings.hangMs());
    }

    public synchronized boolean nextLookupFails() {
        return random(-(++lookups)).nextDouble() < settings.lookupErrorRate();
    }

    private Random random(long n) {
        return new Random(settings.seed() * 0x9E3779B97F4A7C15L + n * 0xBF58476D1CE4E5B9L);
    }
}
