package dev.ledgerline.payments.config;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param clientKeys client id to API key
 * @param sweepAfter how long a PROCESSING payment may sit before the sweeper re-queues it.
 *                   Must be longer than a bank call can take.
 * @param pendingSweepAfter the same for PENDING. Longer, so a slow queue is not made slower by extra messages.
 */
@ConfigurationProperties("ledgerline")
public record LedgerlineProperties(
        Map<String, String> clientKeys,
        String adminKey,
        @DefaultValue("30s") Duration sweepAfter,
        @DefaultValue("2m") Duration pendingSweepAfter,
        @DefaultValue RateLimit rateLimit,
        @DefaultValue Kafka kafka,
        @DefaultValue Outbox outbox,
        @DefaultValue Worker worker,
        @DefaultValue Bank bank,
        @DefaultValue Reconciliation reconciliation) {

    /** Token bucket for write requests, per client. A per-client override of 0 means unlimited. */
    public record RateLimit(@DefaultValue("true") boolean enabled,
                            @DefaultValue("20") int perSecond,
                            @DefaultValue("40") int burst,
                            @DefaultValue Map<String, Integer> overrides) {
    }

    public record Kafka(@DefaultValue("payments.requested") String topic,
                        @DefaultValue("payments.requested.dlt") String deadLetterTopic,
                        @DefaultValue("payment-worker") String consumerGroup,
                        @DefaultValue("12") int partitions) {
    }

    public record Outbox(@DefaultValue("200") int batchSize) {
    }

    public record Worker(@DefaultValue("12") int concurrency,
                         @DefaultValue("8") int maxAttempts,
                         @DefaultValue("1s") Duration retryBase,
                         @DefaultValue("60s") Duration retryMax) {
    }

    public record Bank(@DefaultValue("http://localhost:8090") String url,
                       @DefaultValue("") String apiKey,
                       @DefaultValue("1s") Duration connectTimeout,
                       @DefaultValue("2s") Duration readTimeout) {
    }

    public record Reconciliation(@DefaultValue("60s") Duration gracePeriod) {
    }
}
