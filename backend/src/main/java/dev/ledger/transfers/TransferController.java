package dev.ledger.transfers;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.Csv;
import dev.ledger.common.Currencies;
import dev.ledger.common.Money;
import dev.ledger.common.PageResult;
import dev.ledger.common.web.Params;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import dev.ledger.ledger.JournalQueries;
import dev.ledger.outbox.EventQueries;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/transfers")
@Tag(name = "Transfers")
public class TransferController {

    public record CreateTransferRequest(
            @NotNull UUID sourceAccountId,
            @NotNull UUID destinationAccountId,
            @NotBlank @Size(min = 3, max = 3) String currency,
            @NotBlank String amountMinor,
            @Size(max = 140) String memo,
            @Pattern(regexp = "^[A-Za-z0-9._/-]{1,40}$", message = "Use up to 40 letters, digits or . _ / -") String externalReference) {
    }

    public record PreviewRequest(@NotNull UUID sourceAccountId, @NotNull UUID destinationAccountId,
                                 @NotBlank String currency, @NotBlank String amountMinor) {
    }

    public record ReverseRequest(@NotBlank @Size(max = 300) String reason) {
    }

    public record TransferTrace(TransferQueries.TransferView transfer, List<JournalQueries.JournalView> journals,
                                List<TransferQueries.AttemptView> attempts, TransferQueries.RiskCaseView riskCase,
                                TransferQueries.HoldView hold, List<EventQueries.EventView> events,
                                List<EventQueries.ReceiptView> receipts, TransferQueries.ReconciliationView reconciliation,
                                List<AuditLog.AuditEntry> audit) {
    }

    private static final Set<String> STATES = Set.of("PENDING_REVIEW", "POSTED", "REJECTED", "FAILED", "REVERSED");

    private final WorkspaceAccess access;
    private final TransferService service;
    private final TransferQueries queries;
    private final TransferPreview preview;
    private final JournalQueries journals;
    private final EventQueries events;
    private final AuditLog audit;
    private final Currencies currencies;

    public TransferController(WorkspaceAccess access, TransferService service, TransferQueries queries, TransferPreview preview,
                              JournalQueries journals, EventQueries events, AuditLog audit, Currencies currencies) {
        this.access = access;
        this.service = service;
        this.queries = queries;
        this.preview = preview;
        this.journals = journals;
        this.events = events;
        this.audit = audit;
        this.currencies = currencies;
    }

    @GetMapping
    public PageResult<TransferQueries.TransferView> list(@PathVariable UUID workspaceId,
                                                         @RequestParam(required = false) String q,
                                                         @RequestParam(required = false) String state,
                                                         @RequestParam(required = false) String kind,
                                                         @RequestParam(required = false) UUID accountId,
                                                         @RequestParam(required = false) String currency,
                                                         @RequestParam(required = false) String from,
                                                         @RequestParam(required = false) String to,
                                                         @RequestParam(required = false) String risk,
                                                         @RequestParam(required = false) String sort,
                                                         @RequestParam(required = false) String direction,
                                                         @RequestParam(required = false) Integer page,
                                                         @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        return queries.list(workspaceId, filter(q, state, kind, accountId, currency, from, to, risk, sort, direction),
                PageResult.clampPage(page), PageResult.clampSize(size));
    }

    @GetMapping(value = "/export.csv", produces = "text/csv")
    public ResponseEntity<byte[]> export(@PathVariable UUID workspaceId, @RequestParam(required = false) String q,
                                         @RequestParam(required = false) String state, @RequestParam(required = false) String kind,
                                         @RequestParam(required = false) UUID accountId,
                                         @RequestParam(required = false) String currency,
                                         @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        access.require(workspaceId, Role.VIEWER);
        var rows = queries.list(workspaceId, filter(q, state, kind, accountId, currency, from, to, null, null, null), 0, 100).items();
        List<TransferQueries.TransferView> all = new java.util.ArrayList<>(rows);
        int page = 1;
        while (all.size() < 10_000 && rows.size() == 100) {
            rows = queries.list(workspaceId, filter(q, state, kind, accountId, currency, from, to, null, null, null), page++, 100).items();
            all.addAll(rows);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(Csv.row("created_at_utc", "reference", "kind", "state", "source_code", "source_name", "destination_code",
                "destination_name", "amount", "currency", "external_reference", "memo", "failure_code", "reconciliation"));
        for (var t : all) {
            sb.append(Csv.row(t.createdAt().toString(), t.reference(), t.kind(), t.state(), t.source().code(), t.source().name(),
                    t.destination().code(), t.destination().name(), Money.plain(Long.parseLong(t.amountMinor()), t.scale()),
                    t.currency(), t.externalReference(), t.memo(), t.failureCode(), t.reconciliation()));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"transfers.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/preview")
    @Operation(summary = "Validate a transfer and predict its outcome without posting")
    public TransferPreview.Preview preview(@PathVariable UUID workspaceId, @Valid @RequestBody PreviewRequest body) {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        long amount = Money.parseTransferAmount(body.amountMinor(), "amountMinor");
        String ccy = currencies.require(body.currency(), "currency").code();
        return preview.preview(body.sourceAccountId(), body.destinationAccountId(), ccy, amount, actor);
    }

    @PostMapping
    @Operation(summary = "Create a transfer. Idempotent per Idempotency-Key header; the response state is authoritative.")
    public ResponseEntity<TransferQueries.TransferView> create(@PathVariable UUID workspaceId,
                                                               @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                               @Valid @RequestBody CreateTransferRequest body) {
        Actor actor = access.require(workspaceId, Role.OPERATOR);
        String idem = Params.idempotencyKey(key);
        long amount = Money.parseTransferAmount(body.amountMinor(), "amountMinor");
        String ccy = currencies.require(body.currency(), "currency").code();
        var outcome = service.create(new TransferCommand("TRANSFER", body.sourceAccountId(), body.destinationAccountId(), ccy,
                amount, body.memo(), body.externalReference(), idem), actor);
        var view = queries.find(workspaceId, outcome.transferId()).orElseThrow();
        return ResponseEntity.status(outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", Boolean.toString(outcome.replayed()))
                .body(view);
    }

    @GetMapping("/{transferId}")
    public TransferTrace trace(@PathVariable UUID workspaceId, @PathVariable UUID transferId) {
        access.require(workspaceId, Role.VIEWER);
        var t = queries.find(workspaceId, transferId)
                .orElseThrow(() -> ApiException.notFound("TRANSFER_NOT_FOUND", "Transfer not found."));
        return new TransferTrace(t, journals.forTransfer(workspaceId, transferId), queries.attempts(workspaceId, transferId),
                queries.riskCase(workspaceId, transferId).orElse(null), queries.hold(workspaceId, transferId).orElse(null),
                events.forAggregate(workspaceId, transferId), events.receipts(workspaceId, transferId, 20),
                queries.reconciliation(workspaceId, transferId, t.reference()).orElse(null),
                audit.forTarget(workspaceId, "transfer", transferId.toString()));
    }

    @PostMapping("/{transferId}/reverse")
    public TransferQueries.TransferView reverse(@PathVariable UUID workspaceId, @PathVariable UUID transferId,
                                                @Valid @RequestBody ReverseRequest body) {
        Actor actor = access.require(workspaceId, Role.REVIEWER);
        service.reverse(transferId, body.reason(), actor);
        return queries.find(workspaceId, transferId).orElseThrow();
    }

    private TransferQueries.Filter filter(String q, String state, String kind, UUID accountId, String currency, String from,
                                          String to, String risk, String sort, String direction) {
        return new TransferQueries.Filter(q == null ? null : q.substring(0, Math.min(q.length(), 80)),
                Params.oneOf(state, "state", STATES), Params.oneOf(kind, "kind", Set.of("TRANSFER", "FUNDING")), accountId,
                currency == null || currency.isBlank() ? null : currencies.require(currency, "currency").code(),
                Params.instantOrDate(from, "from", false), Params.instantOrDate(to, "to", true),
                risk, sort, direction);
    }
}
