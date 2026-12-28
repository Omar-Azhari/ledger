package dev.ledger.outbox;

import dev.ledger.common.LedgerProperties;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Topics are declared so {@code KafkaAdmin} creates them when the broker is reachable at start.
 * If the broker is down at start, the relay keeps events pending and the dev/compose brokers
 * auto-create the topic on first publish.
 */
@Configuration
public class KafkaTopics {

    @Bean
    NewTopic transferEventsTopic(LedgerProperties props) {
        return TopicBuilder.name(props.outbox().topic()).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic transferEventsDeadLetterTopic(LedgerProperties props) {
        return TopicBuilder.name(props.outbox().topic() + ".DLT").partitions(3).replicas(1).build();
    }
}
