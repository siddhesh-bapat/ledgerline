package dev.ledgerline.payments.ratelimit;

import dev.ledgerline.payments.config.LedgerlineProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * A token bucket per client, shared by all API processes through Redis.
 *
 * <p>If Redis is down, requests are let through. The limiter only protects capacity. Double charging is prevented
 * by PostgreSQL, so refusing payments because a side system is down would do more harm than good.
 */
@Component
public class RateLimiter {
    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    /** After a failure, leave Redis alone for a while, so an outage does not add a timeout to every request. */
    private static final Duration PAUSE_AFTER_FAILURE = Duration.ofSeconds(2);

    /** Runs atomically inside Redis and uses Redis' clock, so API processes need not agree on the time. */
    private static final DefaultRedisScript<Long> TAKE = new DefaultRedisScript<>("""
            local rate, burst = tonumber(ARGV[1]), tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local b = redis.call('HMGET', KEYS[1], 'tokens', 'at')
            local tokens = tonumber(b[1]) or burst
            tokens = math.min(burst, tokens + math.max(0, now - (tonumber(b[2]) or now)) * rate / 1000)
            local wait = 0
            if tokens >= 1 then tokens = tokens - 1 else wait = math.ceil((1 - tokens) * 1000 / rate) end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'at', now)
            redis.call('PEXPIRE', KEYS[1], math.ceil(burst * 1000 / rate) + 1000)
            return wait""", Long.class);

    private final StringRedisTemplate redis;
    private final LedgerlineProperties.RateLimit settings;
    private final MeterRegistry metrics;
    private volatile long skipUntil = System.nanoTime();

    RateLimiter(StringRedisTemplate redis, LedgerlineProperties properties, MeterRegistry metrics) {
        this.redis = redis;
        this.settings = properties.rateLimit();
        this.metrics = metrics;
        // Start every counter at zero: Prometheus cannot see the first jump of a counter that did not exist yet.
        for (String result : List.of("allowed", "limited", "unavailable")) counter(result);
    }

    /** @return zero if the request may proceed, otherwise how long the client should wait */
    public Duration acquire(String client) {
        int rate = settings.overrides().getOrDefault(client, settings.perSecond());
        if (!settings.enabled() || rate == 0) return Duration.ZERO;
        if (System.nanoTime() - skipUntil < 0) return letThrough();
        try {
            Long wait = redis.execute(TAKE, List.of("ratelimit:" + client), String.valueOf(rate),
                    String.valueOf(Math.max(settings.burst(), rate)));
            count(wait == 0 ? "allowed" : "limited");
            return Duration.ofMillis(wait);
        } catch (DataAccessException e) {
            skipUntil = System.nanoTime() + PAUSE_AFTER_FAILURE.toNanos();
            log.warn("Redis is unavailable, letting requests through: {}", e.getMessage());
            return letThrough();
        }
    }

    private Duration letThrough() {
        count("unavailable");
        return Duration.ZERO;
    }

    private void count(String result) {
        counter(result).increment();
    }

    private Counter counter(String result) {
        return metrics.counter("ledgerline.ratelimit.decisions", "result", result);
    }
}
