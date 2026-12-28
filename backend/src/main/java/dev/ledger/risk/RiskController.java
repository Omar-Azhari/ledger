package dev.ledger.risk;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.Currencies;
import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import dev.ledger.transfers.TransferQueries;
import dev.ledger.transfers.TransferService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/risk")
@Tag(name = "Risk review")
public class RiskController {

    public record CaseView(UUID id, String status, String severity, int ruleVersion, JsonNode findings, Instant createdAt,
                           UUID decidedById, String decidedByName, Instant decidedAt, String decisionReason,
                           String outcomeDetail, TransferQueries.TransferView transfer, String sourceAvailableMinor,
                           boolean canDecide, String cannotDecideReason) {
    }

    public record DecisionRequest(@NotNull TransferService.Decision decision, @Size(max = 300) String reason) {
    }

    public record RulesUpdate(@NotNull RiskRules rules, @NotBlank @Size(max = 200) String comment) {
    }

    public record RulesView(RiskRuleRepository.RuleVersion active, List<RiskRuleRepository.RuleVersion> history) {
    }

    private final WorkspaceAccess access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransferQueries transfers;
    private final TransferService service;
    private final RiskRuleRepository rules;
    private final AuditLog audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public RiskController(WorkspaceAccess access, JdbcClient jdbc, JsonMapper json, TransferQueries transfers,
                          TransferService service, RiskRuleRepository rules, AuditLog audit, TransactionTemplate tx,
                          Clock clock, Currencies currencies) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.transfers = transfers;
        this.service = service;
        this.rules = rules;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    @GetMapping("/cases")
    public PageResult<CaseView> cases(@PathVariable UUID workspaceId, @RequestParam(required = false) String status,
                                      @RequestParam(required = false) String severity,
                                      @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        Actor actor = access.require(workspaceId, Role.VIEWER);
        int pg = PageResult.clampPage(page);
        int sz = PageResult.clampSize(size);
        StringBuilder where = new StringBuilder(" WHERE rc.workspace_id = :ws");
        Map<String, Object> p = new HashMap<>();
        p.put("ws", workspaceId);
        if (status != null && !status.isBlank()) {
            if ("DECIDED".equalsIgnoreCase(status)) {
                where.append(" AND rc.status <> 'OPEN'");
            } else {
                where.append(" AND rc.status = :status");
                p.put("status", status.toUpperCase());
            }
        }
        if (severity != null && !severity.isBlank()) {
            where.append(" AND rc.severity = :severity");
            p.put("severity", severity.toUpperCase());
        }
        long total = jdbc.sql("SELECT count(*) FROM risk_cases rc" + where).params(p).query(Long.class).single();
        p.put("limit", sz);
        p.put("offset", pg * sz);
        String order = " ORDER BY CASE rc.status WHEN 'OPEN' THEN 0 ELSE 1 END, "
                + "CASE rc.severity WHEN 'HIGH' THEN 0 WHEN 'MEDIUM' THEN 1 ELSE 2 END, rc.created_at";
        List<CaseView> items = jdbc.sql("""
                        SELECT rc.*, u.display_name, b.posted_minor - b.held_minor AS src_available
                          FROM risk_cases rc
                          JOIN transfers t ON t.id = rc.transfer_id
                          JOIN account_balances b ON b.account_id = t.source_account_id
                          LEFT JOIN users u ON u.id = rc.decided_by""" + where + order + " LIMIT :limit OFFSET :offset")
                .params(p)
                .query((rs, n) -> {
                    UUID transferId = Sql.uuid(rs, "transfer_id");
                    var t = transfers.find(workspaceId, transferId).orElseThrow();
                    boolean open = "OPEN".equals(rs.getString("status"));
                    String why = null;
                    if (!actor.role().atLeast(Role.REVIEWER)) {
                        why = "Requires the reviewer role.";
                    } else if (t.createdById().equals(actor.userId())) {
                        why = "You created this transfer; another reviewer must decide it.";
                    } else if (!open) {
                        why = "Already decided.";
                    }
                    return new CaseView(Sql.uuid(rs, "id"), rs.getString("status"), rs.getString("severity"),
                            rs.getInt("rule_version"), json.readTree(rs.getString("findings")), Sql.instant(rs, "created_at"),
                            Sql.uuid(rs, "decided_by"), rs.getString("display_name"), Sql.instant(rs, "decided_at"),
                            rs.getString("decision_reason"), rs.getString("outcome_detail"), t,
                            Long.toString(rs.getLong("src_available")), why == null, why);
                })
                .list();
        return new PageResult<>(items, pg, sz, total);
    }

    @PostMapping("/cases/{caseId}/decision")
    public TransferQueries.TransferView decide(@PathVariable UUID workspaceId, @PathVariable UUID caseId,
                                               @Valid @RequestBody DecisionRequest body) {
        Actor actor = access.require(workspaceId, Role.REVIEWER);
        UUID transferId = service.decide(caseId, body.decision(), body.reason(), actor);
        return transfers.find(workspaceId, transferId).orElseThrow();
    }

    @GetMapping("/rules")
    public RulesView rules(@PathVariable UUID workspaceId) {
        access.require(workspaceId, Role.VIEWER);
        List<RiskRuleRepository.RuleVersion> history = rules.history(workspaceId, 20);
        if (history.isEmpty()) {
            throw ApiException.notFound("RULES_NOT_FOUND", "No risk rules configured.");
        }
        return new RulesView(history.get(0), history);
    }

    @PutMapping("/rules")
    public RulesView updateRules(@PathVariable UUID workspaceId, @Valid @RequestBody RulesUpdate body) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        body.rules().validate();
        int version = tx.execute(s -> {
            int v = rules.insertNext(workspaceId, body.rules(), body.comment().trim(), actor.userId(), clock.instant());
            audit.record(actor, "risk.rules_updated", "risk_rules", Integer.toString(v), Map.of("version", v,
                    "comment", body.comment().trim()));
            return v;
        });
        return rules(workspaceId);
    }
}
