package dev.ledger.support;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Base for tests against the real schema on real PostgreSQL. Relay and consumer roles are off;
 * Kafka tests enable them explicitly. Tests never delete ledger rows (the schema forbids it):
 * each test creates its own workspace and asserts inside it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "ledger.roles.relay=false",
        "ledger.roles.consumer=false",
        "ledger.demo.seed-on-empty=false",
        "ledger.security.bcrypt-strength=4",
        "ledger.security.mutations-per-minute=100000",
        "spring.kafka.bootstrap-servers=127.0.0.1:9",
        "spring.kafka.admin.auto-create=false",
        "spring.datasource.hikari.maximum-pool-size=40",
        "logging.level.dev.ledger=WARN",
        "logging.level.org.springframework=WARN",
        "logging.level.org.flywaydb=WARN",
        "logging.level.com.zaxxer=WARN",
        "logging.level.io.zonky=WARN",
        "logging.level.org.apache.kafka=ERROR"
})
public abstract class IntegrationTest {

    private static final String URL = TestDatabase.newDatabase("ledger_it");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> URL);
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @Autowired
    protected Fixtures fx;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected MockMvc mvc;
}
