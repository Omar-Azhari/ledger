package dev.ledger.transfers;

import dev.ledger.common.Sql;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Write-side access to transfers, attempts, holds and risk cases. */
@Repository
public class TransferRepository {

    public record TransferRow(UUID id, UUID workspaceId, String reference, String kind, UUID sourceAccountId,
                              UUID destinationAccountId, String currency, long amountMinor, String memo,
                              String externalReference, String state, String failureCode, String failureDetail,
                              String idempotencyKey, String requestHash, UUID createdBy, Instant createdAt,
                              Instant updatedAt, Instant postedAt, Instant reversedAt) {
    }

    public record HoldRow(UUID id, UUID transferId, UUID accountId, long amountMinor, String status) {
    }

    public record RiskCaseRow(UUID id, UUID workspaceId, UUID transferId, String status, String severity, int ruleVersion) {
    }

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static TransferRow map(ResultSet rs, int n) throws SQLException {
        return new TransferRow(Sql.uuid(rs, "id"), Sql.uuid(rs, "workspace_id"), rs.getString("reference"),
                rs.getString("kind"), Sql.uuid(rs, "source_account_id"), Sql.uuid(rs, "destination_account_id"),
                Sql.ccy(rs, "currency"), rs.getLong("amount_minor"), rs.getString("memo"), rs.getString("external_reference"),
                rs.getString("state"), rs.getString("failure_code"), rs.getString("failure_detail"),
                rs.getString("idempotency_key"), rs.getString("request_hash"), Sql.uuid(rs, "created_by"),
                Sql.instant(rs, "created_at"), Sql.instant(rs, "updated_at"), Sql.instant(rs, "posted_at"),
                Sql.instant(rs, "reversed_at"));
    }

    public Optional<TransferRow> findByKey(UUID workspaceId, String key) {
        return jdbc.sql("SELECT * FROM transfers WHERE workspace_id = :ws AND idempotency_key = :key")
                .param("ws", workspaceId).param("key", key).query(TransferRepository::map).optional();
    }

    public Optional<TransferRow> find(UUID workspaceId, UUID id) {
        return jdbc.sql("SELECT * FROM transfers WHERE workspace_id = :ws AND id = :id")
                .param("ws", workspaceId).param("id", id).query(TransferRepository::map).optional();
    }

    public Optional<TransferRow> findByReference(UUID workspaceId, String reference) {
        return jdbc.sql("SELECT * FROM transfers WHERE workspace_id = :ws AND reference = :ref")
                .param("ws", workspaceId).param("ref", reference).query(TransferRepository::map).optional();
    }

    public Optional<TransferRow> lock(UUID workspaceId, UUID id) {
        return jdbc.sql("SELECT * FROM transfers WHERE workspace_id = :ws AND id = :id FOR UPDATE")
                .param("ws", workspaceId).param("id", id).query(TransferRepository::map).optional();
    }

    public String nextReference(String kind) {
        long n = jdbc.sql("SELECT nextval('transfer_reference_seq')").query(Long.class).single();
        return String.format("SBX-%s-%06d", "FUNDING".equals(kind) ? "FND" : "TRF", n);
    }

    public void insert(TransferRow t) {
        jdbc.sql("""
                        INSERT INTO transfers (id, workspace_id, reference, kind, source_account_id, destination_account_id, currency,
                                               amount_minor, memo, external_reference, state, failure_code, failure_detail,
                                               idempotency_key, request_hash, created_by, created_at, updated_at, posted_at)
                        VALUES (:id, :ws, :ref, :kind, :src, :dst, :ccy, :amount, :memo, :ext, :state, :fcode, :fdetail,
                                :key, :hash, :by, :at, :at, :posted)
                        """)
                .param("id", t.id()).param("ws", t.workspaceId()).param("ref", t.reference()).param("kind", t.kind())
                .param("src", t.sourceAccountId()).param("dst", t.destinationAccountId()).param("ccy", t.currency())
                .param("amount", t.amountMinor()).param("memo", t.memo()).param("ext", t.externalReference())
                .param("state", t.state()).param("fcode", t.failureCode()).param("fdetail", t.failureDetail())
                .param("key", t.idempotencyKey()).param("hash", t.requestHash()).param("by", t.createdBy())
                .param("at", Sql.ts(t.createdAt())).param("posted", Sql.ts(t.postedAt()))
                .update();
    }

    public void markPosted(UUID id, Instant at) {
        jdbc.sql("UPDATE transfers SET state = 'POSTED', posted_at = :at, updated_at = :at WHERE id = :id")
                .param("at", Sql.ts(at)).param("id", id).update();
    }

    public void markFinal(UUID id, String state, String code, String detail, Instant at) {
        jdbc.sql("""
                        UPDATE transfers SET state = :state, failure_code = :code, failure_detail = :detail, updated_at = :at
                         WHERE id = :id
                        """)
                .param("state", state).param("code", code).param("detail", detail).param("at", Sql.ts(at)).param("id", id)
                .update();
    }

    public void markReversed(UUID id, Instant at) {
        jdbc.sql("UPDATE transfers SET state = 'REVERSED', reversed_at = :at, updated_at = :at WHERE id = :id")
                .param("at", Sql.ts(at)).param("id", id).update();
    }

    public void insertAttempt(UUID workspaceId, String key, String hash, UUID transferId, String outcome, UUID actor,
                              String requestId, Instant at) {
        jdbc.sql("""
                        INSERT INTO transfer_attempts (workspace_id, idempotency_key, request_hash, transfer_id, outcome,
                                                       actor_user_id, request_id, received_at)
                        VALUES (:ws, :key, :hash, :transfer, :outcome, :actor, :rid, :at)
                        """)
                .param("ws", workspaceId).param("key", key).param("hash", hash).param("transfer", transferId)
                .param("outcome", outcome).param("actor", actor).param("rid", requestId).param("at", Sql.ts(at))
                .update();
    }

    public void insertHold(UUID id, UUID workspaceId, UUID transferId, UUID accountId, String currency, long amount, Instant at) {
        jdbc.sql("""
                        INSERT INTO holds (id, workspace_id, transfer_id, account_id, currency, amount_minor, status, created_at)
                        VALUES (:id, :ws, :transfer, :account, :ccy, :amount, 'ACTIVE', :at)
                        """)
                .param("id", id).param("ws", workspaceId).param("transfer", transferId).param("account", accountId)
                .param("ccy", currency).param("amount", amount).param("at", Sql.ts(at))
                .update();
    }

    public Optional<HoldRow> activeHold(UUID transferId) {
        return jdbc.sql("SELECT id, transfer_id, account_id, amount_minor, status FROM holds WHERE transfer_id = :t AND status = 'ACTIVE'")
                .param("t", transferId)
                .query((rs, n) -> new HoldRow(Sql.uuid(rs, "id"), Sql.uuid(rs, "transfer_id"), Sql.uuid(rs, "account_id"),
                        rs.getLong("amount_minor"), rs.getString("status")))
                .optional();
    }

    public void resolveHold(UUID holdId, String status, Instant at) {
        jdbc.sql("UPDATE holds SET status = :status, resolved_at = :at WHERE id = :id AND status = 'ACTIVE'")
                .param("status", status).param("at", Sql.ts(at)).param("id", holdId).update();
    }

    public void insertRiskCase(UUID id, UUID workspaceId, UUID transferId, String status, String severity, int ruleVersion,
                               String findingsJson, Instant at, String outcomeDetail) {
        jdbc.sql("""
                        INSERT INTO risk_cases (id, workspace_id, transfer_id, status, severity, rule_version, findings, created_at,
                                                decided_at, outcome_detail)
                        VALUES (:id, :ws, :transfer, :status, :severity, :version, CAST(:findings AS jsonb), :at, :decided, :detail)
                        """)
                .param("id", id).param("ws", workspaceId).param("transfer", transferId).param("status", status)
                .param("severity", severity).param("version", ruleVersion).param("findings", findingsJson)
                .param("at", Sql.ts(at)).param("decided", "OPEN".equals(status) ? null : Sql.ts(at))
                .param("detail", outcomeDetail)
                .update();
    }

    public Optional<RiskCaseRow> lockRiskCase(UUID workspaceId, UUID id) {
        return jdbc.sql("SELECT id, workspace_id, transfer_id, status, severity, rule_version FROM risk_cases WHERE workspace_id = :ws AND id = :id FOR UPDATE")
                .param("ws", workspaceId).param("id", id)
                .query((rs, n) -> new RiskCaseRow(Sql.uuid(rs, "id"), Sql.uuid(rs, "workspace_id"), Sql.uuid(rs, "transfer_id"),
                        rs.getString("status"), rs.getString("severity"), rs.getInt("rule_version")))
                .optional();
    }

    public void decideRiskCase(UUID id, String status, UUID decidedBy, String reason, String outcomeDetail, Instant at) {
        jdbc.sql("""
                        UPDATE risk_cases SET status = :status, decided_by = :by, decided_at = :at, decision_reason = :reason,
                                              outcome_detail = :detail
                         WHERE id = :id AND status = 'OPEN'
                        """)
                .param("status", status).param("by", decidedBy).param("at", Sql.ts(at)).param("reason", reason)
                .param("detail", outcomeDetail).param("id", id)
                .update();
    }

    public Optional<UUID> postingJournalId(UUID transferId) {
        return jdbc.sql("SELECT id FROM journal_transactions WHERE transfer_id = :t AND kind IN ('FUNDING', 'TRANSFER')")
                .param("t", transferId).query(UUID.class).optional();
    }
}
