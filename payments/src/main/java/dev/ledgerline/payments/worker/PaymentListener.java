package dev.ledgerline.payments.worker;

import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** The offset is committed after {@link PaymentProcessor#process} returns, so only durable work is acknowledged. */
@Component
@ConditionalOnBooleanProperty("ledgerline.roles.worker")
class PaymentListener {
    private final PaymentProcessor processor;
    private final JsonMapper json;

    PaymentListener(PaymentProcessor processor, JsonMapper json) {
        this.processor = processor;
        this.json = json;
    }

    @KafkaListener(id = "payment-worker", groupId = "${ledgerline.kafka.consumer-group:payment-worker}", topics = "${ledgerline.kafka.topic:payments.requested}",
            containerFactory = "paymentListenerFactory")
    void onMessage(ConsumerRecord<String, String> message) {
        UUID paymentId = paymentId(message.value());
        try (var ignored = MDC.putCloseable("paymentId", paymentId.toString())) {
            processor.process(paymentId);
        }
    }

    private UUID paymentId(String payload) {
        try {
            return UUID.fromString(json.readTree(payload).path("paymentId").asString());
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            throw new PoisonMessageException("Message is not a payment request");
        }
    }
}
