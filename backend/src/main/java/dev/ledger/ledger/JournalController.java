package dev.ledger.ledger;

import dev.ledger.common.PageResult;
import dev.ledger.common.web.Params;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

/** Read-only journal API. There are no write endpoints: corrections are compensating entries. */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}")
@Tag(name = "Journal")
public class JournalController {

    private final WorkspaceAccess access;
    private final JournalQueries journals;
    private final IntegrityService integrity;

    public JournalController(WorkspaceAccess access, JournalQueries journals, IntegrityService integrity) {
        this.access = access;
        this.journals = journals;
        this.integrity = integrity;
    }

    @GetMapping("/journal")
    public PageResult<JournalQueries.JournalView> list(@PathVariable UUID workspaceId, @RequestParam(required = false) String q,
                                                       @RequestParam(required = false) String kind,
                                                       @RequestParam(required = false) UUID accountId,
                                                       @RequestParam(required = false) String from,
                                                       @RequestParam(required = false) String to,
                                                       @RequestParam(required = false) Integer page,
                                                       @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        return journals.list(workspaceId, q, Params.oneOf(kind, "kind", Set.of("FUNDING", "TRANSFER", "REVERSAL")), accountId,
                Params.instantOrDate(from, "from", false), Params.instantOrDate(to, "to", true),
                PageResult.clampPage(page), PageResult.clampSize(size));
    }

    @GetMapping("/integrity")
    @Operation(summary = "Recompute ledger invariants from the journal and compare with the balance projection")
    public IntegrityService.Report integrity(@PathVariable UUID workspaceId) {
        access.require(workspaceId, Role.VIEWER);
        return integrity.check(workspaceId);
    }
}
