package dev.ledger.accounts;

import dev.ledger.common.ApiException;
import dev.ledger.common.Csv;
import dev.ledger.common.Currencies;
import dev.ledger.common.Money;
import dev.ledger.common.PageResult;
import dev.ledger.common.web.Params;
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
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/accounts")
@Tag(name = "Accounts")
public class AccountController {

    public record AccountView(UUID id, String code, String name, String type, String normalSide, String currency, int scale,
                              String status, String statusReason, Instant statusChangedAt, boolean systemAccount,
                              String postedMinor, String heldMinor, String availableMinor, Instant createdAt,
                              Instant lastActivityAt) {
    }

    public record EntryView(UUID lineId, UUID journalId, String journalReference, String journalKind, Instant postedAt,
                            String description, UUID transferId, String transferReference, String side, String debitMinor,
                            String creditMinor, String runningMinor, String counterpartyCode, String counterpartyName) {
    }

    public record CreateAccountRequest(@NotBlank @Size(max = 80) String name, @NotBlank @Size(min = 3, max = 3) String currency) {
    }

    public record FundRequest(@NotBlank String amountMinor, @Size(max = 40) String externalReference, @Size(max = 140) String memo) {
    }

    public record StatusRequest(@NotNull AccountService.StatusAction action, @NotBlank @Size(max = 200) String reason) {
    }

    private final WorkspaceAccess access;
    private final AccountRepository accounts;
    private final AccountService service;
    private final TransferQueries transferQueries;
    private final Currencies currencies;

    public AccountController(WorkspaceAccess access, AccountRepository accounts, AccountService service,
                             TransferQueries transferQueries, Currencies currencies) {
        this.access = access;
        this.accounts = accounts;
        this.service = service;
        this.transferQueries = transferQueries;
        this.currencies = currencies;
    }

    @GetMapping
    public List<AccountView> list(@PathVariable UUID workspaceId, @RequestParam(required = false) String q,
                                  @RequestParam(required = false) String status, @RequestParam(required = false) String currency,
                                  @RequestParam(required = false) String type) {
        access.require(workspaceId, Role.VIEWER);
        String st = Params.oneOf(status, "status", Set.of("ACTIVE", "FROZEN", "CLOSED"));
        String ty = Params.oneOf(type, "type", Set.of("CUSTOMER", "FUNDING"));
        String ccy = currency == null || currency.isBlank() ? null : currencies.require(currency, "currency").code();
        return accounts.list(workspaceId, q, st, ccy, ty).stream().map(this::view).toList();
    }

    @GetMapping("/{accountId}")
    public AccountView get(@PathVariable UUID workspaceId, @PathVariable UUID accountId) {
        access.require(workspaceId, Role.VIEWER);
        return accounts.find(workspaceId, accountId).map(this::view)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found."));
    }

    @GetMapping("/{accountId}/entries")
    public PageResult<EntryView> entries(@PathVariable UUID workspaceId, @PathVariable UUID accountId,
                                         @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                         @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        accounts.find(workspaceId, accountId).orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found."));
        var result = accounts.entries(workspaceId, accountId, Params.instantOrDate(from, "from", false),
                Params.instantOrDate(to, "to", true), PageResult.clampPage(page), PageResult.clampSize(size));
        return new PageResult<>(result.items().stream().map(AccountController::entry).toList(), result.page(), result.size(), result.total());
    }

    @GetMapping(value = "/{accountId}/entries.csv", produces = "text/csv")
    public ResponseEntity<byte[]> exportEntries(@PathVariable UUID workspaceId, @PathVariable UUID accountId,
                                                @RequestParam(required = false) String from,
                                                @RequestParam(required = false) String to) {
        access.require(workspaceId, Role.VIEWER);
        var account = accounts.find(workspaceId, accountId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found."));
        int scale = currencies.scale(account.currency());
        var rows = accounts.entries(workspaceId, accountId, Params.instantOrDate(from, "from", false),
                Params.instantOrDate(to, "to", true), 0, 10_000).items();
        StringBuilder sb = new StringBuilder();
        sb.append("# Ledger sandbox export. Synthetic data, not a bank statement.\r\n");
        sb.append(Csv.row("posted_at_utc", "journal_reference", "transfer_reference", "description", "counterparty",
                "debit", "credit", "running_balance", "currency"));
        for (var r : rows) {
            boolean debit = "DEBIT".equals(r.side());
            sb.append(Csv.row(r.postedAt().toString(), r.journalReference(), r.transferReference(), r.description(),
                    r.counterpartyCode() == null ? "" : r.counterpartyCode() + " " + r.counterpartyName(),
                    debit ? Money.plain(r.amountMinor(), scale) : "", debit ? "" : Money.plain(r.amountMinor(), scale),
                    Money.plain(r.runningMinor(), scale), account.currency()));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + account.code() + "-entries.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping
    public ResponseEntity<AccountView> create(@PathVariable UUID workspaceId, @Valid @RequestBody CreateAccountRequest body) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        UUID id = service.create(body.name(), body.currency(), actor);
        return ResponseEntity.status(HttpStatus.CREATED).body(get(workspaceId, id));
    }

    @PostMapping("/{accountId}/fund")
    public ResponseEntity<TransferQueries.TransferView> fund(@PathVariable UUID workspaceId, @PathVariable UUID accountId,
                                                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                             @Valid @RequestBody FundRequest body) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        long amount = Money.parseTransferAmount(body.amountMinor(), "amountMinor");
        TransferService.CreateOutcome outcome = service.fund(accountId, amount, Params.idempotencyKey(key),
                body.externalReference(), body.memo(), actor, null);
        var view = transferQueries.find(workspaceId, outcome.transferId()).orElseThrow();
        return ResponseEntity.status(outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", Boolean.toString(outcome.replayed()))
                .body(view);
    }

    @PostMapping("/{accountId}/status")
    public AccountView changeStatus(@PathVariable UUID workspaceId, @PathVariable UUID accountId,
                                    @Valid @RequestBody StatusRequest body) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        service.changeStatus(accountId, body.action(), body.reason(), actor);
        return get(workspaceId, accountId);
    }

    private AccountView view(AccountRepository.AccountRow a) {
        return new AccountView(a.id(), a.code(), a.name(), a.type(), a.normalSide(), a.currency(), currencies.scale(a.currency()),
                a.status(), a.statusReason(), a.statusChangedAt(), a.systemAccount(), Long.toString(a.postedMinor()),
                Long.toString(a.heldMinor()), Long.toString(a.availableMinor()), a.createdAt(), a.lastActivityAt());
    }

    private static EntryView entry(AccountRepository.EntryRow r) {
        boolean debit = "DEBIT".equals(r.side());
        return new EntryView(r.lineId(), r.journalId(), r.journalReference(), r.journalKind(), r.postedAt(), r.description(),
                r.transferId(), r.transferReference(), r.side(), debit ? Long.toString(r.amountMinor()) : null,
                debit ? null : Long.toString(r.amountMinor()), Long.toString(r.runningMinor()), r.counterpartyCode(),
                r.counterpartyName());
    }
}
