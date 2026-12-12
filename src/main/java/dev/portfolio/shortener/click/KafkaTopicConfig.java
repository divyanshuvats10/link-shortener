package dev.portfolio.shortener.click;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Creates the clicks topic at startup (via Spring's KafkaAdmin) instead of relying on
 * broker auto-creation. 3 partitions let up to 3 consumers share the work; clicks are
 * keyed by short code, so each link's clicks stay in order within one partition.
 */
@Configuration
public class KafkaTopicConfig {

    @Bean
    NewTopic clicksTopic(@Value("${app.kafka.clicks-topic}") String topic,
                         @Value("${app.kafka.partitions:3}") int partitions,
                         @Value("${app.kafka.replicas:1}") short replicas) {
        return TopicBuilder.name(topic).partitions(partitions).replicas(replicas).build();
    }
}
