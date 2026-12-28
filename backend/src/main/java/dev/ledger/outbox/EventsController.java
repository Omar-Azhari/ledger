package dev.ledger.outbox;

import dev.ledger.audit.AuditLog;
import dev.ledger.common.ApiException;
import dev.ledger.common.LedgerProperties;
import dev.ledger.common.PageResult;
import dev.ledger.common.Sql;
import dev.ledger.common.web.Params;
import dev.ledger.identity.Actor;
import dev.ledger.identity.Role;
import dev.ledger.identity.WorkspaceAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/workspaces/{workspaceId}/events")
@Tag(name = "Events")
public class EventsController {

    public record Summary(EventQueries.Counts counts, List<ComponentStatus.StatusView> components, BrokerProbe.BrokerStatus broker) {
    }

    public record ConsumerView(List<EventQueries.InboxView> inbox, List<EventQueries.DeadLetterView> deadLetters,
                               List<EventQueries.ReceiptView> receipts) {
    }

    public record RequeueRequest(@Size(max = 200) String reason) {
    }

    private final WorkspaceAccess access;
    private final EventQueries queries;
    private final ComponentStatus components;
    private final BrokerProbe broker;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditLog audit;
    private final KafkaTemplate<String, String> kafka;
    private final LedgerProperties props;
    private final Clock clock;

    public EventsController(WorkspaceAccess access, EventQueries queries, ComponentStatus components, BrokerProbe broker,
                            JdbcClient jdbc, TransactionTemplate tx, AuditLog audit, KafkaTemplate<String, String> kafka,
                            LedgerProperties props, Clock clock) {
        this.access = access;
        this.queries = queries;
        this.components = components;
        this.broker = broker;
        this.jdbc = jdbc;
        this.tx = tx;
        this.audit = audit;
        this.kafka = kafka;
        this.props = props;
        this.clock = clock;
    }

    @GetMapping("/outbox")
    public PageResult<EventQueries.EventView> outbox(@PathVariable UUID workspaceId, @RequestParam(required = false) String status,
                                                     @RequestParam(required = false) String type,
                                                     @RequestParam(required = false) Integer page,
                                                     @RequestParam(required = false) Integer size) {
        access.require(workspaceId, Role.VIEWER);
        return queries.list(workspaceId, Params.oneOf(status, "status", Set.of("PENDING", "PUBLISHED", "DEAD")),
                type == null || type.isBlank() ? null : type.trim(), PageResult.clampPage(page), PageResult.clampSize(size));
    }

    @GetMapping("/summary")
    public Summary summary(@PathVariable UUID workspaceId) {
        access.require(workspaceId, Role.VIEWER);
        return new Summary(queries.counts(workspaceId), components.all(), broker.probe());
    }

    @GetMapping("/consumer")
    public ConsumerView consumer(@PathVariable UUID workspaceId) {
        access.require(workspaceId, Role.VIEWER);
        return new ConsumerView(queries.inbox(workspaceId, 25), queries.deadLetters(workspaceId, 25),
                queries.receipts(workspaceId, null, 25));
    }

    @PostMapping("/outbox/{eventId}/requeue")
    @Operation(summary = "Requeue a DEAD event, or replay a PUBLISHED one (same event id) to exercise consumer deduplication")
    public EventQueries.EventView requeue(@PathVariable UUID workspaceId, @PathVariable UUID eventId,
                                          @Valid @RequestBody(required = false) RequeueRequest body) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        tx.execute(s -> {
            String status = jdbc.sql("SELECT status FROM outbox_events WHERE workspace_id = :ws AND id = :id FOR UPDATE")
                    .param("ws", workspaceId).param("id", eventId).query(String.class).optional()
                    .orElseThrow(() -> ApiException.notFound("EVENT_NOT_FOUND", "Event not found."));
            if ("PENDING".equals(status)) {
                throw ApiException.conflict("ALREADY_PENDING", "The event is already waiting for delivery.");
            }
            jdbc.sql("""
                            UPDATE outbox_events SET status = 'PENDING', next_attempt_at = :now, lease_until = NULL,
                                                     attempts = CASE WHEN status = 'DEAD' THEN 0 ELSE attempts END
                             WHERE id = :id
                            """)
                    .param("now", Sql.ts(clock.instant())).param("id", eventId).update();
            audit.record(actor, "DEAD".equals(status) ? "event.requeued" : "event.replayed", "event", eventId.toString(),
                    Map.of("previousStatus", status, "reason", body == null || body.reason() == null ? "" : body.reason()));
            return null;
        });
        return queries.find(workspaceId, eventId).orElseThrow();
    }

    @PostMapping("/test/poison")
    @Operation(summary = "Demo mode only: publish a deliberately malformed message to show dead-letter handling")
    public Map<String, Object> poison(@PathVariable UUID workspaceId) {
        Actor actor = access.require(workspaceId, Role.ADMIN);
        if (!props.demo().enabled()) {
            throw ApiException.forbidden("DEMO_ONLY", "Fault injection is available in demo mode only.");
        }
        UUID fakeId = UUID.randomUUID();
        var record = new ProducerRecord<String, String>(props.outbox().topic(), fakeId.toString(),
                "{\"eventId\":\"" + fakeId + "\",\"workspaceId\":\"" + workspaceId + "\",\"eventType\":\"transfer.posted\",\"eventVersion\":99,\"note\":\"sandbox fault injection\"}");
        record.headers().add(new RecordHeader("ledger-event-id", fakeId.toString().getBytes(StandardCharsets.UTF_8)));
        record.headers().add(new RecordHeader("ledger-workspace-id", workspaceId.toString().getBytes(StandardCharsets.UTF_8)));
        try {
            kafka.send(record).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw ApiException.unavailable("BROKER_UNAVAILABLE", "The broker did not accept the test message. Is it running?");
        }
        audit.record(actor, "event.fault_injected", "event", fakeId.toString(), Map.of("kind", "unsupported-version"));
        return Map.of("published", true, "eventId", fakeId.toString());
    }
}
