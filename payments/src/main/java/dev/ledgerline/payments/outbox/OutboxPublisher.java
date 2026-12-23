package dev.ledgerline.payments.outbox;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.crash.CrashPoints;
import dev.ledgerline.payments.store.OutboxStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves committed outbox rows to Kafka, at least once.
 *
 * <p>A row is marked published only after Kafka has acknowledged it. A crash in between sends it again, and the
 * worker is built for that. Rows are found by {@code published_at IS NULL}, never by "id greater than the last one
 * seen": ids are handed out before commit, so a cursor could skip a row whose transaction commits late.
 */
@Component
@ConditionalOnBooleanProperty("ledgerline.roles.publisher")
class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private record Pending(OutboxStore.Row row, CompletableFuture<?> ack) {
    }

    private final OutboxStore outbox;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final CrashPoints crash;
    private final String topic;
    private final int batchSize;

    OutboxPublisher(OutboxStore outbox, KafkaTemplate<String, String> kafka, TransactionTemplate tx, CrashPoints crash,
                    LedgerlineProperties properties) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.tx = tx;
        this.crash = crash;
        this.topic = properties.kafka().topic();
        this.batchSize = properties.outbox().batchSize();
    }

    @Scheduled(fixedDelayString = "${ledgerline.outbox.poll-interval:50ms}")
    void drain() {
        while (publishBatch() == batchSize) {
            // A full batch means there is probably more waiting.
        }
    }

    /** @return how many rows were published */
    private int publishBatch() {
        Integer published = tx.execute(status -> {
            List<OutboxStore.Row> rows = outbox.lockBacklog(batchSize);
            if (rows.isEmpty()) return 0;
            crash.reached(CrashPoints.PUBLISHER_BEFORE_SEND);
            List<Long> acknowledged = send(rows);
            crash.reached(CrashPoints.PUBLISHER_AFTER_SEND);
            if (!acknowledged.isEmpty()) outbox.markPublished(acknowledged);
            return acknowledged.size();
        });
        if (published > 0) crash.reached(CrashPoints.PUBLISHER_AFTER_COMMIT);
        return published;
    }

    /** Sends every row, then waits. Rows that fail stay in the outbox for the next poll. */
    private List<Long> send(List<OutboxStore.Row> rows) {
        List<Pending> pending = new ArrayList<>();
        try {
            for (var row : rows) pending.add(new Pending(row, kafka.send(topic, row.messageKey(), row.payload())));
        } catch (KafkaException e) {
            log.warn("Kafka is not accepting messages, will retry: {}", e.getMessage());
        }
        kafka.flush();
        List<Long> acknowledged = new ArrayList<>();
        for (Pending p : pending) {
            try {
                p.ack().get();  // bounded by the producer's delivery.timeout.ms
                acknowledged.add(p.row().id());
                try (var ignored = MDC.putCloseable("paymentId", p.row().messageKey())) {
                    log.info("Published to Kafka");
                }
            } catch (ExecutionException e) {
                log.warn("Outbox row {} was not acknowledged, will retry: {}", p.row().id(), e.getCause().getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return acknowledged;
    }
}
