package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.domain.PaymentState;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Measures the system as a whole, from its shared state. Consumer lag is read from the broker rather than from the
 * workers, because the moment it matters most is when no worker is alive to report it.
 */
@Component
@ConditionalOnBooleanProperty("ledgerline.roles.jobs")
class SystemGauges implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(SystemGauges.class);

    private final JdbcClient jdbc;
    private final Admin kafka;
    private final String topic;
    private final String group;
    private final Map<PaymentState, AtomicLong> byState = new HashMap<>();
    private final AtomicLong outboxBacklog;
    private final AtomicLong outboxOldestSeconds;
    private final AtomicLong deadLetters;
    private final AtomicLong mismatches;
    private final AtomicLong lag;

    SystemGauges(JdbcClient jdbc, KafkaAdmin admin, LedgerlineProperties properties, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.kafka = Admin.create(admin.getConfigurationProperties());
        this.topic = properties.kafka().topic();
        this.group = properties.kafka().consumerGroup();
        for (PaymentState s : PaymentState.values()) {
            byState.put(s, metrics.gauge("ledgerline.payments", io.micrometer.core.instrument.Tags.of("state", s.name()), new AtomicLong()));
        }
        outboxBacklog = metrics.gauge("ledgerline.outbox.backlog", new AtomicLong());
        outboxOldestSeconds = metrics.gauge("ledgerline.outbox.oldest.seconds", new AtomicLong());
        deadLetters = metrics.gauge("ledgerline.dead.letters.open", new AtomicLong());
        mismatches = metrics.gauge("ledgerline.reconciliation.mismatches", new AtomicLong());
        lag = metrics.gauge("ledgerline.consumer.lag", new AtomicLong());
    }

    private record StateCount(PaymentState state, long count) {
    }

    @Scheduled(fixedDelayString = "${ledgerline.gauge-interval:5s}")
    void refreshDatabase() {
        Map<PaymentState, Long> counts = jdbc.sql("SELECT state, count(*) AS count FROM payments GROUP BY state")
                .query(StateCount.class).list().stream().collect(Collectors.toMap(StateCount::state, StateCount::count));
        byState.forEach((s, gauge) -> gauge.set(counts.getOrDefault(s, 0L)));
        outboxBacklog.set(number("SELECT count(*) FROM outbox WHERE published_at IS NULL"));
        outboxOldestSeconds.set(number("SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)::bigint FROM outbox WHERE published_at IS NULL"));
        deadLetters.set(number("SELECT count(*) FROM dead_letters WHERE status = 'OPEN'"));
        mismatches.set(number("SELECT coalesce((SELECT mismatch_count FROM reconciliation_runs WHERE status = 'COMPLETED' ORDER BY id DESC LIMIT 1), 0)"));
    }

    @Scheduled(fixedDelayString = "${ledgerline.gauge-interval:5s}")
    void refreshLag() throws InterruptedException {
        try {
            var partitions = kafka.describeTopics(java.util.List.of(topic)).allTopicNames().get(5, TimeUnit.SECONDS)
                    .get(topic).partitions().stream().map(p -> new TopicPartition(topic, p.partition())).toList();
            var committed = kafka.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
            var ends = kafka.listOffsets(partitions.stream().collect(Collectors.toMap(p -> p, p -> OffsetSpec.latest())))
                    .all().get(5, TimeUnit.SECONDS);
            long total = 0;
            for (TopicPartition p : partitions) {
                var done = committed.get(p);
                total += Math.max(0, ends.get(p).offset() - (done == null ? 0 : done.offset()));
            }
            lag.set(total);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            log.warn("Could not read consumer lag: {}", String.valueOf(e.getCause()));
        }
    }

    private long number(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Override
    public void destroy() {
        kafka.close(java.time.Duration.ofSeconds(2));
    }
}
