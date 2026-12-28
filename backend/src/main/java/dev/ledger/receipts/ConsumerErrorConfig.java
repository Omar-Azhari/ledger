package dev.ledger.receipts;

import dev.ledger.audit.Redactor;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.Sql;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;

/**
 * Bounded retry and dead-letter handling for the receipt consumer.
 *
 * <p>Transient failures are retried {@code ledger.consumer.max-attempts} times in total with a
 * fixed 1 s back-off. {@link ReceiptConsumer.PoisonEventException} skips retries. After the last
 * attempt the record is written to {@code consumer_dead_letters} (visible on the Events screen)
 * and published to the {@code .DLT} topic, and the consumer moves on. A dead-lettered valid
 * event can be redelivered by requeueing its outbox row; the inbox keeps that safe.
 */
@Configuration
@ConditionalOnProperty(name = "ledger.roles.consumer", havingValue = "true")
public class ConsumerErrorConfig {

    private static final Logger log = LoggerFactory.getLogger(ConsumerErrorConfig.class);

    @Bean
    DefaultErrorHandler receiptErrorHandler(KafkaTemplate<String, String> template, JdbcClient jdbc, Clock clock,
                                            LedgerProperties props) {
        DeadLetterPublishingRecoverer dlt = new DeadLetterPublishingRecoverer(template);
        DefaultErrorHandler handler = new DefaultErrorHandler((ConsumerRecord<?, ?> record, Exception ex) -> {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            String error = Redactor.text(cause.getClass().getSimpleName() + ": " + cause.getMessage());
            String payload = record.value() == null ? null : Redactor.text(record.value().toString());
            UUID eventId = header(record, "ledger-event-id");
            UUID workspaceId = header(record, "ledger-workspace-id");
            try {
                jdbc.sql("""
                                INSERT INTO consumer_dead_letters (consumer, workspace_id, event_id, topic, kafka_partition, kafka_offset,
                                                                   error, payload_excerpt, created_at)
                                VALUES (:c, :ws, :e, :topic, :p, :o, :error, :payload, :at)
                                """)
                        .param("c", props.consumer().name()).param("ws", workspaceId).param("e", eventId)
                        .param("topic", record.topic()).param("p", record.partition()).param("o", record.offset())
                        .param("error", error.length() > 500 ? error.substring(0, 500) : error)
                        .param("payload", payload == null ? null : payload.substring(0, Math.min(payload.length(), 1000)))
                        .param("at", Sql.ts(clock.instant()))
                        .update();
            } catch (RuntimeException dbError) {
                log.error("Could not record dead letter for {}-{}@{}: {}", record.topic(), record.partition(), record.offset(),
                        dbError.toString());
            }
            try {
                dlt.accept(record, ex);
            } catch (RuntimeException publishError) {
                log.warn("Could not publish to DLT: {}", publishError.toString());
            }
            log.warn("Dead-lettered {}-{}@{}: {}", record.topic(), record.partition(), record.offset(), error);
        }, new FixedBackOff(1000L, Math.max(0, props.consumer().maxAttempts() - 1)));
        handler.addNotRetryableExceptions(ReceiptConsumer.PoisonEventException.class);
        return handler;
    }

    private static UUID header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        if (h == null) {
            return null;
        }
        try {
            return UUID.fromString(new String(h.value(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
