package dev.ledger.audit;

import dev.ledger.common.PageResult;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/audit")
@Tag(name = "Audit")
public class AuditController {

    private final WorkspaceAccess access;
    private final AuditLog audit;

    public AuditController(WorkspaceAccess access, AuditLog audit) {
        this.access = access;
        this.audit = audit;
    }

    @GetMapping
    public PageResult<AuditLog.AuditEntry> list(@PathVariable UUID workspaceId, @RequestParam(required = false) String targetType,
                                                @RequestParam(required = false) String targetId,
                                                @RequestParam(required = false) String action,
                                                @RequestParam(required = false) Integer page,
                                                @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        return audit.list(workspaceId, targetType, targetId, action, PageResult.clampPage(page), PageResult.clampSize(size));
    }
}
