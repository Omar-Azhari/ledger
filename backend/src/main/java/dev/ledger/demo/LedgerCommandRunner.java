package dev.ledger.demo;

import dev.ledger.common.LedgerProperties;
import dev.ledger.ledger.IntegrityService;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.Locale;

/**
 * One-shot operator commands, selected with {@code LEDGER_COMMAND}:
 * <ul>
 *   <li>{@code seed}: create the demo dataset if the database has no workspace.</li>
 *   <li>{@code reset}: drop every Ledger table, re-run migrations and seed. Refused unless demo
 *       mode is enabled and {@code LEDGER_RESET_CONFIRM=reset-sandbox-data}.</li>
 *   <li>{@code verify}: run the ledger integrity check over all workspaces and exit 0 when
 *       healthy, 2 otherwise. Also the projection reconciliation command.</li>
 * </ul>
 * With no command the application starts normally and seeds an empty database when
 * {@code ledger.demo.seed-on-empty} is true.
 */
@Component
@Order(0)
public class LedgerCommandRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LedgerCommandRunner.class);

    private final LedgerProperties props;
    private final DemoSeeder seeder;
    private final IntegrityService integrity;
    private final Flyway flyway;
    private final JsonMapper json;
    private final ConfigurableApplicationContext context;

    public LedgerCommandRunner(LedgerProperties props, DemoSeeder seeder, IntegrityService integrity, Flyway flyway,
                               JsonMapper json, ConfigurableApplicationContext context) {
        this.props = props;
        this.seeder = seeder;
        this.integrity = integrity;
        this.flyway = flyway;
        this.json = json;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        String command = props.command() == null ? "" : props.command().trim().toLowerCase(Locale.ROOT);
        switch (command) {
            case "" -> {
                if (props.demo().enabled() && props.demo().seedOnEmpty()) {
                    seeder.seedIfEmpty();
                }
            }
            case "seed" -> exit(seeder.seedIfEmpty() ? "seeded" : "already seeded", 0);
            case "reset" -> {
                if (!props.demo().enabled() || !"reset-sandbox-data".equals(System.getenv("LEDGER_RESET_CONFIRM"))) {
                    log.error("reset refused: requires ledger.demo.enabled=true and LEDGER_RESET_CONFIRM=reset-sandbox-data");
                    exit("reset refused", 1);
                    return;
                }
                Flyway.configure().configuration(flyway.getConfiguration()).cleanDisabled(false).load().clean();
                flyway.migrate();
                seeder.seedIfEmpty();
                exit("reset complete", 0);
            }
            case "verify" -> {
                IntegrityService.Report report = integrity.check(null);
                System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
                exit(report.healthy() ? "ledger healthy" : "ledger integrity check FAILED", report.healthy() ? 0 : 2);
            }
            default -> exit("unknown LEDGER_COMMAND '" + command + "' (use seed, reset or verify)", 64);
        }
    }

    private void exit(String message, int code) {
        log.info("command finished: {} (exit {})", message, code);
        int status = SpringApplication.exit(context, () -> code);
        System.exit(status);
    }
}
