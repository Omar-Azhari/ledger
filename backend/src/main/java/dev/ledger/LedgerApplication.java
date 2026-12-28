package dev.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Ledger: a sandbox double-entry transaction engine.
 *
 * <p>One artifact, three process roles (see {@code ledger.roles.*}): the HTTP API, the outbox
 * relay and the event consumer. Local development runs all three in one JVM; Docker Compose runs
 * the API and a worker (relay and consumer) as separate containers from the same image.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class LedgerApplication {

    public static void main(String[] args) {
        SpringApplication.run(LedgerApplication.class, args);
    }
}
