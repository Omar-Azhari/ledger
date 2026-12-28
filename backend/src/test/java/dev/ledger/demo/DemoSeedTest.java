package dev.ledger.demo;

import dev.ledger.ledger.IntegrityService;
import dev.ledger.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** The demo dataset is built through the real services and leaves a healthy ledger. */
@SpringBootTest
@TestPropertySource(properties = {
        "ledger.roles.relay=false",
        "ledger.roles.consumer=false",
        "ledger.demo.seed-on-empty=false",
        "ledger.security.bcrypt-strength=4",
        "spring.kafka.bootstrap-servers=127.0.0.1:9",
        "spring.kafka.admin.auto-create=false",
        "logging.level.org.springframework=WARN",
        "logging.level.io.zonky=WARN",
        "logging.level.org.flywaydb=WARN"
})
class DemoSeedTest {

    private static final String URL = TestDatabase.newDatabase("ledger_seed");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> URL);
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    @Autowired
    DemoSeeder seeder;

    @Autowired
    IntegrityService integrity;

    @Autowired
    JdbcClient jdbc;

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void seedBuildsTheDocumentedScenariosAndAHealthyLedger() {
        assertThat(seeder.seedIfEmpty()).isTrue();
        assertThat(seeder.seedIfEmpty()).isFalse();

        IntegrityService.Report report = integrity.check(null);
        assertThat(report.healthy()).isTrue();
        assertThat(report.unbalancedJournals()).isZero();
        assertThat(report.projectionDrift()).isZero();

        assertThat(count("SELECT count(*) FROM workspaces")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM transfers WHERE state = 'PENDING_REVIEW'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM risk_cases WHERE status = 'APPROVED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM risk_cases WHERE status = 'REJECTED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM transfers WHERE state = 'REVERSED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM transfers WHERE failure_code = 'INSUFFICIENT_FUNDS'")).isGreaterThanOrEqualTo(2);
        assertThat(count("SELECT count(*) FROM transfers WHERE failure_code = 'SOURCE_ACCOUNT_FROZEN'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM accounts WHERE status = 'CLOSED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM accounts WHERE status = 'FROZEN'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM statement_imports")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM reconciliation_matches WHERE method = 'MANUAL'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM statement_lines WHERE status = 'DISMISSED'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM statement_lines WHERE status = 'EXCEPTION'")).isGreaterThanOrEqualTo(2);
        assertThat(count("SELECT count(*) FROM transfers WHERE kind = 'TRANSFER'")).isGreaterThan(100);
        // Every transfer, journal line and account stays inside its own workspace.
        assertThat(count("""
                SELECT count(*) FROM journal_lines l JOIN accounts a ON a.id = l.account_id WHERE a.workspace_id <> l.workspace_id
                """)).isZero();
    }
}
