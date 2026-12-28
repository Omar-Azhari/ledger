package dev.ledger.outbox;

import dev.ledger.audit.Redactor;
import dev.ledger.common.LedgerProperties;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Probes the broker for the Events screen: reachability and consumer group lag per partition.
 * Short timeouts keep the screen responsive during an outage. Results are cached for 3 s.
 */
@Component
public class BrokerProbe {

    public record PartitionLag(int partition, long endOffset, long committedOffset, long lag) {
    }

    public record BrokerStatus(boolean reachable, String bootstrap, int brokers, String error, String consumerGroup,
                               long totalLag, List<PartitionLag> partitions, Instant checkedAt) {
    }

    private final KafkaAdmin kafkaAdmin;
    private final LedgerProperties props;
    private final Clock clock;
    private AdminClient client;
    private BrokerStatus cached;

    public BrokerProbe(KafkaAdmin kafkaAdmin, LedgerProperties props, Clock clock) {
        this.kafkaAdmin = kafkaAdmin;
        this.props = props;
        this.clock = clock;
    }

    public synchronized BrokerStatus probe() {
        Instant now = clock.instant();
        if (cached != null && cached.checkedAt().plusSeconds(3).isAfter(now)) {
            return cached;
        }
        Object configured = kafkaAdmin.getConfigurationProperties().get(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG);
        String bootstrap = configured instanceof java.util.Collection<?> list
                ? String.join(",", list.stream().map(String::valueOf).toList())
                : String.valueOf(configured);
        try {
            AdminClient admin = client();
            int brokers = admin.describeCluster().nodes().get(2, TimeUnit.SECONDS).size();
            String group = "ledger-receipts";
            Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(group)
                    .partitionsToOffsetAndMetadata().get(2, TimeUnit.SECONDS);
            var description = admin.describeTopics(List.of(props.outbox().topic())).allTopicNames().get(2, TimeUnit.SECONDS);
            Map<TopicPartition, OffsetSpec> request = new HashMap<>();
            description.get(props.outbox().topic()).partitions()
                    .forEach(p -> request.put(new TopicPartition(props.outbox().topic(), p.partition()), OffsetSpec.latest()));
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> ends = admin.listOffsets(request).all().get(2, TimeUnit.SECONDS);
            List<PartitionLag> parts = new ArrayList<>();
            long total = 0;
            for (var e : ends.entrySet()) {
                long end = e.getValue().offset();
                OffsetAndMetadata c = committed.get(e.getKey());
                long done = c == null ? 0 : c.offset();
                long lag = Math.max(0, end - done);
                total += lag;
                parts.add(new PartitionLag(e.getKey().partition(), end, done, lag));
            }
            parts.sort((a, b) -> Integer.compare(a.partition(), b.partition()));
            cached = new BrokerStatus(true, bootstrap, brokers, null, group, total, parts, now);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            cached = new BrokerStatus(false, bootstrap, 0, Redactor.text(cause.getClass().getSimpleName() + ": " + cause.getMessage()),
                    "ledger-receipts", -1, List.of(), now);
        }
        return cached;
    }

    private AdminClient client() {
        if (client == null) {
            Map<String, Object> config = new HashMap<>(kafkaAdmin.getConfigurationProperties());
            config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 2000);
            config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 2500);
            config.put(AdminClientConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG, 5000);
            client = AdminClient.create(config);
        }
        return client;
    }

    @PreDestroy
    synchronized void close() {
        if (client != null) {
            client.close(java.time.Duration.ofSeconds(2));
        }
    }
}
