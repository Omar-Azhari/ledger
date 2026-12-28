package dev.ledger.reconciliation;

import dev.ledger.common.ApiException;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.PageResult;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/reconciliation")
@Tag(name = "Reconciliation")
public class ReconciliationController {

    public record FormatView(String id, String label, List<String> header, String dateFormat) {
    }

    public record MatchRequest(@NotNull UUID transferId, @NotBlank @Size(max = 300) String reason) {
    }

    public record DismissRequest(@NotBlank @Size(max = 300) String reason) {
    }

    private final WorkspaceAccess access;
    private final ReconciliationService service;
    private final ReconciliationQueries queries;
    private final LedgerProperties props;
    private final Clock clock;

    public ReconciliationController(WorkspaceAccess access, ReconciliationService service, ReconciliationQueries queries,
                                    LedgerProperties props, Clock clock) {
        this.access = access;
        this.service = service;
        this.queries = queries;
        this.props = props;
        this.clock = clock;
    }

    @GetMapping("/formats")
    public List<FormatView> formats(@PathVariable UUID workspaceId) {
        access.require(workspaceId, Role.VIEWER);
        return StatementFormat.ALL.stream().map(f -> new FormatView(f.id(), f.label(), f.header(),
                f == StatementFormat.CLEARING_V1 ? "yyyy-MM-dd" : "dd/MM/yyyy")).toList();
    }

    @GetMapping("/imports")
    public PageResult<ReconciliationQueries.ImportView> imports(@PathVariable UUID workspaceId,
                                                                @RequestParam(required = false) Integer page,
                                                                @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        return queries.imports(workspaceId, PageResult.clampPage(page), PageResult.clampSize(size));
    }

    @GetMapping("/imports/{importId}")
    public ReconciliationQueries.ImportDetail detail(@PathVariable UUID workspaceId, @PathVariable UUID importId) {
        access.require(workspaceId, Role.VIEWER);
        return queries.detail(workspaceId, importId, props.reconciliation().dateWindowDays())
                .orElseThrow(() -> ApiException.notFound("IMPORT_NOT_FOUND", "Import not found."));
    }

    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Upload a statement CSV (UTF-8, at most 1 MiB and 5,000 rows)")
    public ResponseEntity<ReconciliationQueries.ImportDetail> upload(@PathVariable UUID workspaceId,
                                                                     @RequestPart("file") MultipartFile file,
                                                                     @RequestParam(value = "format", required = false) String format,
                                                                     @RequestParam(value = "sourceLabel", required = false) String sourceLabel)
            throws IOException {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        if (file.getSize() > props.reconciliation().maxFileBytes()) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Statements are limited to 1 MiB.");
        }
        UUID id = service.importStatement(format, file.getOriginalFilename(), sourceLabel, file.getBytes(), actor);
        return ResponseEntity.status(HttpStatus.CREATED).body(detail(workspaceId, id));
    }

    @GetMapping(value = "/sample.csv", produces = "text/csv")
    @Operation(summary = "Download a generated fictional statement with deliberate exceptions")
    public ResponseEntity<byte[]> sample(@PathVariable UUID workspaceId, @RequestParam(defaultValue = "14") int days) {
        access.require(workspaceId, Role.VIEWER);
        String csv = service.sampleStatement(workspaceId, Math.max(1, Math.min(60, days)));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + sampleName() + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/imports/sample")
    @Operation(summary = "Generate the sample statement and import it through the normal parser")
    public ResponseEntity<ReconciliationQueries.ImportDetail> importSample(@PathVariable UUID workspaceId,
                                                                           @RequestParam(defaultValue = "14") int days) {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        String csv = service.sampleStatement(workspaceId, Math.max(1, Math.min(60, days)));
        UUID id = service.importStatement(StatementFormat.CLEARING_V1.id(), sampleName(), "Sandbox clearing partner (fictional)",
                csv.getBytes(StandardCharsets.UTF_8), actor);
        return ResponseEntity.status(HttpStatus.CREATED).body(detail(workspaceId, id));
    }

    @PostMapping("/lines/{lineId}/match")
    public ReconciliationQueries.ImportDetail match(@PathVariable UUID workspaceId, @PathVariable UUID lineId,
                                                    @Valid @RequestBody MatchRequest body,
                                                    @RequestParam UUID importId) {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        service.manualMatch(lineId, body.transferId(), body.reason(), actor);
        return detail(workspaceId, importId);
    }

    @PostMapping("/lines/{lineId}/dismiss")
    public ReconciliationQueries.ImportDetail dismiss(@PathVariable UUID workspaceId, @PathVariable UUID lineId,
                                                      @Valid @RequestBody DismissRequest body, @RequestParam UUID importId) {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        service.dismiss(lineId, body.reason(), actor);
        return detail(workspaceId, importId);
    }

    private String sampleName() {
        LocalDate today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        return "sandbox-clearing-" + today + "-" + clock.millis() % 100000 + ".csv";
    }
}
