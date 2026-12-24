package dev.ledgerline.payments.worker;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.store.DatabaseTrouble;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;

/** What happens when processing a message throws. Bank trouble never gets here: it is an answer, not an exception. */
@Configuration
public class WorkerKafkaConfig {
    /** Why a message was given up on. Spring adds headers too, but those describe its own wrapper exception. */
    public static final String ERROR_HEADER = "ledgerline-error";
    private static final Logger log = LoggerFactory.getLogger(WorkerKafkaConfig.class);

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> paymentListenerFactory(
            ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka, LedgerlineProperties properties) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (message, e) -> new TopicPartition(properties.kafka().deadLetterTopic(), 0));
        recoverer.setHeadersFunction((message, e) -> new RecordHeaders().add(ERROR_HEADER, rootCause(e).getBytes(StandardCharsets.UTF_8)));
        var handler = new DefaultErrorHandler(recoverer, fewRetries());
        handler.setBackOffFunction((message, e) -> DatabaseTrouble.causes(e) ? retryForever() : fewRetries());
        handler.addNotRetryableExceptions(PoisonMessageException.class);
        handler.setRetryListeners((message, e, attempt) ->
                log.warn("Attempt {} on message {}-{} failed", attempt, message.partition(), message.offset(), e));

        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumers);
        factory.setConcurrency(properties.worker().concurrency());
        factory.setCommonErrorHandler(handler);
        factory.getContainerProperties().setAckMode(AckMode.RECORD);
        return factory;
    }

    /** For the listener that stores dead letters: it has nowhere else to send a failure, so it never gives up. */
    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> deadLetterListenerFactory(ConsumerFactory<String, String> consumers) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumers);
        factory.setCommonErrorHandler(new DefaultErrorHandler(retryForever()));
        factory.getContainerProperties().setAckMode(AckMode.RECORD);
        return factory;
    }

    private static String rootCause(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private static BackOff fewRetries() {
        var b = new ExponentialBackOff(200, 2);
        b.setJitter(100);
        b.setMaxAttempts(4);
        return b;
    }

    /** With the database down every message would fail, and dead-lettering them all would only add work. */
    private static BackOff retryForever() {
        var b = new ExponentialBackOff(500, 2);
        b.setJitter(250);
        b.setMaxInterval(10_000);
        return b;
    }
}
