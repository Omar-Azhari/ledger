package dev.ledger.ledger;

import dev.ledger.outbox.ComponentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the ledger integrity check every minute in the worker process and records the result as
 * the {@code integrity-monitor} component status. A failure is logged at ERROR with counts only.
 */
@Component
@ConditionalOnProperty(name = "ledger.roles.relay", havingValue = "true")
public class IntegrityMonitor {

    private static final Logger log = LoggerFactory.getLogger(IntegrityMonitor.class);

    private final IntegrityService integrity;
    private final ComponentStatus status;

    public IntegrityMonitor(IntegrityService integrity, ComponentStatus status) {
        this.integrity = integrity;
        this.status = status;
    }

    @Scheduled(initialDelay = 15_000, fixedDelay = 60_000)
    public void check() {
        try {
            IntegrityService.Report r = integrity.check(null);
            String detail = r.journals() + " journals, " + r.unbalancedJournals() + " unbalanced, " + r.projectionDrift()
                    + " drift, " + r.negativeBalances() + " negative, " + r.orphanPostedTransfers() + " orphan";
            status.report("integrity-monitor", r.healthy(), detail);
            if (!r.healthy()) {
                log.error("ledger integrity check failed: {}", detail);
            }
        } catch (RuntimeException e) {
            status.report("integrity-monitor", false, "check failed: " + e.getClass().getSimpleName());
            log.error("ledger integrity check could not run", e);
        }
    }
}
