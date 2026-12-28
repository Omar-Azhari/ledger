package dev.ledger.identity;

import dev.ledger.common.Currencies;
import dev.ledger.common.LedgerProperties;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}")
@Tag(name = "Workspace")
public class WorkspaceController {

    public record WorkspaceSettings(UUID id, String name, Role yourRole, List<IdentityRepository.Member> members,
                                    List<Currencies.Currency> currencies, boolean demoMode, Limits limits) {
    }

    public record Limits(String maxTransferMinor, int maxStatementBytes, int maxStatementRows, int reversalWindowDays,
                         int loginAttemptsPerMinute, int mutationsPerMinute) {
    }

    private final WorkspaceAccess access;
    private final IdentityRepository identity;
    private final Currencies currencies;
    private final LedgerProperties props;

    public WorkspaceController(WorkspaceAccess access, IdentityRepository identity, Currencies currencies, LedgerProperties props) {
        this.access = access;
        this.identity = identity;
        this.currencies = currencies;
        this.props = props;
    }

    @GetMapping("/settings")
    public WorkspaceSettings settings(@PathVariable UUID workspaceId) {
        Actor actor = access.require(workspaceId, Role.VIEWER);
        return new WorkspaceSettings(workspaceId, identity.workspaceName(workspaceId).orElse(""), actor.role(),
                identity.members(workspaceId), currencies.all(), props.demo().enabled(),
                new Limits(Long.toString(dev.ledger.common.Money.MAX_TRANSFER_MINOR), props.reconciliation().maxFileBytes(),
                        props.reconciliation().maxRows(), props.posting().reversalWindowDays(),
                        props.security().loginAttemptsPerMinute(), props.security().mutationsPerMinute()));
    }
}
