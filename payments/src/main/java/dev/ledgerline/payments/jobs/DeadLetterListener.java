package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.store.DeadLetterStore;
import dev.ledgerline.payments.worker.WorkerKafkaConfig;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Copies the dead-letter topic into a table, where it can be listed and replayed. */
@Component
@ConditionalOnBooleanProperty("ledgerline.roles.jobs")
class DeadLetterListener {
    private static final Logger log = LoggerFactory.getLogger(DeadLetterListener.class);
    private final DeadLetterStore store;

    DeadLetterListener(DeadLetterStore store) {
        this.store = store;
    }

    @KafkaListener(id = "dead-letters", groupId = "${ledgerline.kafka.consumer-group:payment-worker}-dead-letters",
            topics = "${ledgerline.kafka.dead-letter-topic:payments.requested.dlt}", containerFactory = "deadLetterListenerFactory")
    void onDeadLetter(ConsumerRecord<String, String> message) {
        var header = message.headers().lastHeader(WorkerKafkaConfig.ERROR_HEADER);
        String error = header == null ? "unknown" : new String(header.value(), StandardCharsets.UTF_8);
        store.save(message.partition(), message.offset(), message.key(), message.value(), error);
        log.warn("Dead letter stored for key {}", message.key());
    }
}
