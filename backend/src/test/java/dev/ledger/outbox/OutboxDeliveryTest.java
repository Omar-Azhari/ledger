package dev.ledger.outbox;

import dev.ledger.support.Fixtures;
import dev.ledger.support.TestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import dev.ledger.support.TestKafkaBroker;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Outbox to Kafka to consumer against a real KRaft broker that the test stops and restarts.
 * Covers: outage at boot, outage mid-run, recovery, exactly one receipt per effect, duplicate
 * suppression on replay (at-least-once delivery), and the consumer dead-letter path.
 */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(properties = {
        "ledger.demo.seed-on-empty=false",
        "ledger.security.bcrypt-strength=4",
        "ledger.security.mutations-per-minute=100000",
        "logging.level.dev.ledger=WARN",
        "logging.level.org.springframework=WARN",
        "logging.level.org.flywaydb=WARN",
        "logging.level.com.zaxxer=WARN",
        "logging.level.io.zonky=WARN",
        "logging.level.org.apache.kafka=ERROR",
        "ledger.roles.relay=true",
        "ledger.roles.consumer=true",
        "ledger.outbox.poll-interval-ms=200",
        "spring.kafka.admin.auto-create=false",
        "spring.kafka.consumer.properties.reconnect.backoff.max.ms=1000",
        "spring.kafka.producer.properties.reconnect.backoff.max.ms=1000"
})
class OutboxDeliveryTest {

    private static final TestKafkaBroker BROKER = new TestKafkaBroker();

    /** Own database: the relay claims oldest first, so other suites' unpublished events would come first. */
    private static final String OWN_DB = TestDatabase.newDatabase("ledger_outbox");

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", BROKER::bootstrap);
        registry.add("spring.datasource.url", () -> OWN_DB);
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @Autowired
    Fixtures fx;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventQueries events;

    @Autowired
    KafkaTemplate<String, String> kafka;

    @AfterAll
    static void stopBroker() {
        BROKER.stop();
    }

    private static void await(String what, Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("timed out waiting for " + what);
    }

    private long count(String sql, UUID ws) {
        return fx.count(sql, ws);
    }

    @Test
    @Order(1)
    void outagesDelayDeliveryButEachEffectHappensOnce() throws Exception {
        Fixtures.Ws w = fx.workspace(Fixtures.noRules());
        UUID a = fx.account(w, "Alpha", "USD", 100_000);
        UUID b = fx.account(w, "Beta", "USD", 0);
        for (int i = 0; i < 5; i++) {
            fx.transfer(w.operator(), a, b, "USD", 1_000 + i);
        }
        assertThat(count("SELECT count(*) FROM outbox_events WHERE workspace_id = ?", w.id())).isEqualTo(6);

        // 1. Broker down since boot: events stay PENDING with recorded attempts, never DEAD.
        await("failed publish attempts", Duration.ofSeconds(30), () ->
                count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND attempts > 0", w.id()) > 0);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND status = 'PENDING'", w.id())).isEqualTo(6);
        assertThat(count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND status = 'DEAD'", w.id())).isZero();
        assertThat(count("SELECT count(*) FROM consumer_inbox WHERE workspace_id = ?", w.id())).isZero();

        // 2. Broker starts: everything is delivered; 1 funding credit + 5 x (debit + credit) = 11 receipts.
        BROKER.start();
        await("delivery after first recovery", Duration.ofSeconds(120), () ->
                count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND status = 'PUBLISHED'", w.id()) == 6
                        && count("SELECT count(*) FROM receipts WHERE workspace_id = ?", w.id()) == 11);

        // 3. Broker stops mid-run, more transfers post (the ledger does not depend on Kafka).
        BROKER.stop();
        fx.transfer(w.operator(), a, b, "USD", 2_000);
        fx.transfer(w.operator(), a, b, "USD", 2_001);
        await("failed attempts during second outage", Duration.ofSeconds(30), () ->
                count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND status = 'PENDING' AND attempts > 0", w.id()) == 2);

        // 4. Broker restarts on the same ports and log directory: the backlog drains.
        BROKER.start();
        await("delivery after second recovery", Duration.ofSeconds(120), () ->
                count("SELECT count(*) FROM outbox_events WHERE workspace_id = ? AND status = 'PUBLISHED'", w.id()) == 8
                        && count("SELECT count(*) FROM receipts WHERE workspace_id = ?", w.id()) == 15);
        assertThat(count("SELECT count(*) FROM consumer_inbox WHERE workspace_id = ?", w.id())).isEqualTo(8);

        // 5. Replay a published event: delivered again, counted as a duplicate, no new receipt.
        UUID replayed = jdbc.sql("SELECT id FROM outbox_events WHERE workspace_id = :ws ORDER BY created_at DESC LIMIT 1")
                .param("ws", w.id()).query(UUID.class).single();
        jdbc.sql("UPDATE outbox_events SET status = 'PENDING', next_attempt_at = now() WHERE id = :id").param("id", replayed).update();
        await("duplicate suppressed", Duration.ofSeconds(60), () ->
                count("SELECT coalesce(sum(duplicate_count), 0) FROM consumer_inbox WHERE workspace_id = ?", w.id()) >= 1);
        assertThat(count("SELECT count(*) FROM receipts WHERE workspace_id = ?", w.id())).isEqualTo(15);
        assertThat(fx.count("SELECT publish_count FROM outbox_events WHERE id = ?", replayed)).isEqualTo(2);
        assertThat(events.counts(w.id()).duplicatesSuppressed()).isGreaterThanOrEqualTo(1);
        assertThat(fx.integrity(w).healthy()).isTrue();
    }

    @Test
    @Order(2)
    void poisonMessageIsRetriedBoundedThenDeadLettered() throws Exception {
        BROKER.start();
        Fixtures.Ws w = fx.workspace();
        ProducerRecord<String, String> record = new ProducerRecord<>("ledger.transfer-events.v1", "poison",
                "{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"transfer.posted\",\"eventVersion\":99,\"workspaceId\":\""
                        + w.id() + "\"}");
        record.headers().add("ledger-workspace-id", w.id().toString().getBytes(StandardCharsets.UTF_8));
        await("broker accepts writes", Duration.ofSeconds(60), () -> {
            try {
                kafka.send(record).get();
                return true;
            } catch (Exception e) {
                return false;
            }
        });
        await("dead letter row", Duration.ofSeconds(60), () ->
                count("SELECT count(*) FROM consumer_dead_letters WHERE workspace_id = ?", w.id()) == 1);
        assertThat(jdbc.sql("SELECT error FROM consumer_dead_letters WHERE workspace_id = :ws").param("ws", w.id())
                .query(String.class).single()).containsIgnoringCase("version");
    }
}
