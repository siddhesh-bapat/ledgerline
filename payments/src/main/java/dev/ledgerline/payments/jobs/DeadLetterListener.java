package dev.ledgerline.payments.jobs;

import dev.ledgerline.payments.store.DeadLetterStore;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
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
        String error = header(message, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN) + ": " + header(message, KafkaHeaders.DLT_EXCEPTION_MESSAGE);
        store.save(message.partition(), message.offset(), message.key(), message.value(), error);
        log.warn("Dead letter stored for key {}", message.key());
    }

    private static String header(ConsumerRecord<?, ?> message, String name) {
        var h = message.headers().lastHeader(name);
        return h == null || h.value() == null ? "unknown" : new String(h.value(), StandardCharsets.UTF_8);
    }
}
