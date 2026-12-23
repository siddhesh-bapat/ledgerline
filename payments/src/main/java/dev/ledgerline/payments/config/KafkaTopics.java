package dev.ledgerline.payments.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

/** Creates the topics from any role that uses Kafka. The API does not, so it starts and works without a broker. */
@Configuration
@ConditionalOnExpression("${ledgerline.roles.publisher:false} or ${ledgerline.roles.worker:false} or ${ledgerline.roles.jobs:false}")
class KafkaTopics {
    @Bean
    KafkaAdmin.NewTopics topics(LedgerlineProperties p) {
        NewTopic requests = TopicBuilder.name(p.kafka().topic()).partitions(p.kafka().partitions()).build();
        NewTopic dead = TopicBuilder.name(p.kafka().deadLetterTopic()).partitions(1).build();
        return new KafkaAdmin.NewTopics(requests, dead);
    }
}
