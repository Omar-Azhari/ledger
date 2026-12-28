import { useState, type ReactNode } from "react";
import { Link, useParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Undo2 } from "lucide-react";
import { api } from "../api/client";
import type { Transfer, TransferTrace } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtDateTime, titleCase } from "../lib/format";
import { Dialog } from "../ui/Dialog";
import { Badge, Callout, Field, Loading, Money, PageHeader, RefId, describedBy, type Tone } from "../ui/primitives";
import { CaseStatus, EventStatus, ReconStatus, SeverityBadge, TransferState } from "../ui/status";
import { JournalCard } from "../ui/JournalCard";
import { ProblemCallout, fieldErrors } from "../ui/errors";
import { useToast } from "../ui/Toast";

export function TransferDetailPage() {
  const { transferId = "" } = useParams();
  const ws = useWorkspace();
  const path = useWsPath();
  const [reversing, setReversing] = useState(false);

  const trace = useQuery({
    queryKey: ["transfer", ws.workspaceId, transferId],
    queryFn: () => api<TransferTrace>(path(`/transfers/${transferId}`)),
    refetchInterval: (q) => (q.state.data?.events.some((e) => e.status !== "PUBLISHED" || !e.consumer) ? 3000 : false),
  });

  if (trace.isError) {
    return (
      <div className="page">
        <PageHeader title="Transfer" eyebrow={<Link to={`${ws.base}/transfers`}>Transfers</Link>} />
        <ProblemCallout error={trace.error} />
      </div>
    );
  }
  const data = trace.data;
  if (!data) {
    return (
      <div className="page">
        <div className="panel">
          <Loading label="Loading transfer" />
        </div>
      </div>
    );
  }
  const t = data.transfer;
  const canReverse = ws.can("REVIEWER") && t.state === "POSTED" && t.kind === "TRANSFER";

  return (
    <div className="page">
      <PageHeader
        eyebrow={
          <>
            <Link to={`${ws.base}/transfers`}>Transfers</Link>
            <span aria-hidden="true">/</span>
            <span>{t.kind === "FUNDING" ? "Funding" : "Transfer"}</span>
          </>
        }
        title={
          <span className="row" style={{ gap: 10 }}>
            <span className="mono" style={{ fontWeight: 500 }}>
              {t.reference}
            </span>
            <TransferState state={t.state} />
          </span>
        }
        lede={
          <>
            <Money minor={t.amountMinor} scale={t.scale} currency={t.currency} /> from{" "}
            <Link to={`${ws.base}/accounts/${t.source.id}`}>{t.source.name}</Link> to{" "}
            <Link to={`${ws.base}/accounts/${t.destination.id}`}>{t.destination.name}</Link>
          </>
        }
        actions={
          <>
            {t.state === "PENDING_REVIEW" && data.riskCase && (
              <Link className="btn primary" to={`${ws.base}/risk?case=${data.riskCase.id}`}>
                Open risk case
              </Link>
            )}
            {canReverse && (
              <button type="button" className="btn" onClick={() => setReversing(true)}>
                <Undo2 size={15} aria-hidden="true" /> Reverse
              </button>
            )}
          </>
        }
      />

      <div className="grid-main-side">
        <div className="stack">
          {(t.state === "FAILED" || t.state === "REJECTED") && (
            <Callout tone="bad" title={t.state === "FAILED" ? "Failed: no journal was posted" : "Rejected: no journal was posted"}>
              <span className="mono">{t.failureCode}</span> · {t.failureDetail}
            </Callout>
          )}
          {t.state === "PENDING_REVIEW" && (
            <Callout tone="warn" title="Held for review">
              {data.hold ? (
                <>
                  <Money minor={data.hold.amountMinor} scale={t.scale} currency={t.currency} /> is reserved on {t.source.name}. Approval posts the journal and
                  captures the hold; rejection releases it.
                </>
              ) : (
                "Waiting for a reviewer decision."
              )}
            </Callout>
          )}
          {t.state === "REVERSED" && (
            <Callout tone="info" title="Reversed by a compensating journal">
              The original journal is unchanged. A second journal with the opposite lines restores both balances.
            </Callout>
          )}

          <section className="panel" aria-labelledby="life-h">
            <div className="panel-head">
              <h2 id="life-h">Lifecycle</h2>
              <span className="hint">From request to delivered receipts</span>
            </div>
            <div className="panel-body">
              <Lifecycle data={data} base={ws.base} />
            </div>
          </section>

          <section className="panel" aria-labelledby="jr-h">
            <div className="panel-head">
              <h2 id="jr-h">Journals</h2>
              <span className="hint">{data.journals.length === 0 ? "None posted" : `${data.journals.length} posted, append-only`}</span>
            </div>
            <div className="panel-body stack">
              {data.journals.length === 0 ? (
                <p className="muted">
                  {t.state === "PENDING_REVIEW" ? "The journal is posted only if a reviewer approves." : "No journal: this transfer never changed a balance."}
                </p>
              ) : (
                data.journals.map((j) => <JournalCard key={j.id} journal={j} base={ws.base} scale={t.scale} />)
              )}
            </div>
          </section>

          <section className="panel" aria-labelledby="ev-h">
            <div className="panel-head">
              <h2 id="ev-h">Events and receipts</h2>
              <span className="hint">Outbox rows written in the posting transaction, then published to Kafka</span>
            </div>
            {data.events.length === 0 ? (
              <div className="panel-body muted">No events: failed and rejected transfers publish nothing.</div>
            ) : (
              <div className="table-wrap">
                <table className="data">
                  <caption className="visually-hidden">Outbox events for this transfer</caption>
                  <thead>
                    <tr>
                      <th scope="col">Event</th>
                      <th scope="col">Outbox</th>
                      <th scope="col" className="r">
                        Attempts
                      </th>
                      <th scope="col">Consumer</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.events.map((e) => (
                      <tr key={e.id}>
                        <td>
                          <div className="cell-stack">
                            <span className="mono small">{e.eventType}</span>
                            <span className="sub mono">{e.id}</span>
                          </div>
                        </td>
                        <td>
                          <EventStatus status={e.status} />
                          {e.publishedAt && <div className="xs muted">{fmtDateTime(e.publishedAt)}</div>}
                        </td>
                        <td className="r num">
                          {e.attempts}
                          {e.publishCount > 1 && <div className="xs muted">published {e.publishCount}×</div>}
                        </td>
                        <td>
                          {e.consumer ? (
                            <>
                              <Badge tone="ok">Processed once</Badge>
                              {e.consumer.duplicateCount > 0 && <div className="xs muted">{e.consumer.duplicateCount} duplicate(s) ignored</div>}
                            </>
                          ) : (
                            <Badge tone="warn">Not yet</Badge>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            {data.receipts.length > 0 && (
              <div className="panel-body stack-sm" style={{ borderTop: "1px solid var(--line)" }}>
                <h3>Receipts written by the consumer</h3>
                {data.receipts.map((r) => (
                  <div key={r.id} className="row between small" style={{ flexWrap: "nowrap" }}>
                    <span>
                      <span className="tag">{r.kind === "DEBIT_ADVICE" ? "Debit advice" : "Credit advice"}</span> {r.accountCode}
                    </span>
                    <Money minor={r.amountMinor} scale={t.scale} currency={r.currency} />
                  </div>
                ))}
              </div>
            )}
          </section>
        </div>

        <div className="stack">
          <section className="panel" aria-labelledby="det-h">
            <div className="panel-head">
              <h2 id="det-h">Details</h2>
            </div>
            <div className="panel-body">
              <dl className="kv">
                <dt>Amount</dt>
                <dd>
                  <Money minor={t.amountMinor} scale={t.scale} currency={t.currency} />
                </dd>
                <dt>From</dt>
                <dd>
                  <Link to={`${ws.base}/accounts/${t.source.id}`}>{t.source.name}</Link>
                  <div className="mono xs muted">{t.source.code}</div>
                </dd>
                <dt>To</dt>
                <dd>
                  <Link to={`${ws.base}/accounts/${t.destination.id}`}>{t.destination.name}</Link>
                  <div className="mono xs muted">{t.destination.code}</div>
                </dd>
                <dt>Memo</dt>
                <dd>{t.memo ?? <span className="muted">—</span>}</dd>
                <dt>External ref.</dt>
                <dd>
                  <RefId value={t.externalReference} />
                </dd>
                <dt>Idempotency key</dt>
                <dd>
                  <RefId value={t.idempotencyKey} copy label="idempotency key" />
                </dd>
                <dt>Created</dt>
                <dd>
                  {fmtDateTime(t.createdAt)}
                  <div className="xs muted">by {t.createdByName}</div>
                </dd>
                <dt>Posted</dt>
                <dd>{fmtDateTime(t.postedAt)}</dd>
                {t.reversedAt && (
                  <>
                    <dt>Reversed</dt>
                    <dd>{fmtDateTime(t.reversedAt)}</dd>
                  </>
                )}
                <dt>Reconciliation</dt>
                <dd>
                  <ReconStatus value={t.reconciliation} />
                  {data.reconciliation?.importId && (
                    <div className="xs">
                      <Link to={`${ws.base}/reconciliation/${data.reconciliation.importId}`}>
                        {data.reconciliation.importFileName} line {data.reconciliation.lineNo}
                      </Link>
                    </div>
                  )}
                </dd>
                <dt>Transfer id</dt>
                <dd>
                  <RefId value={t.id} copy label="transfer id" />
                </dd>
              </dl>
            </div>
          </section>

          {data.riskCase && (
            <section className="panel" aria-labelledby="risk-h">
              <div className="panel-head">
                <h2 id="risk-h">Risk case</h2>
                <CaseStatus status={data.riskCase.status} />
              </div>
              <div className="panel-body stack-sm">
                {data.riskCase.findings.map((f) => (
                  <div key={f.rule} className="row small" style={{ alignItems: "flex-start", flexWrap: "nowrap" }}>
                    <SeverityBadge severity={f.severity} />
                    <span>
                      <span className="mono xs">{f.rule}</span>
                      <div>{f.explanation}</div>
                    </span>
                  </div>
                ))}
                <div className="xs muted">Rules version {data.riskCase.ruleVersion}</div>
                {data.riskCase.decidedByName && (
                  <div className="small">
                    {titleCase(data.riskCase.status)} by {data.riskCase.decidedByName}, {fmtDateTime(data.riskCase.decidedAt)}
                    {data.riskCase.decisionReason && <div className="muted">“{data.riskCase.decisionReason}”</div>}
                  </div>
                )}
              </div>
            </section>
          )}

          <section className="panel" aria-labelledby="aud-h">
            <div className="panel-head">
              <h2 id="aud-h">Audit trail</h2>
            </div>
            {data.audit.length === 0 ? (
              <div className="panel-body muted small">No audit entries.</div>
            ) : (
              <ul className="attention">
                {data.audit.map((a) => (
                  <li key={a.id}>
                    <div className="item" style={{ gridTemplateColumns: "minmax(0,1fr) auto" }}>
                      <span>
                        <span className="mono xs" style={{ display: "block" }}>
                          {a.action}
                        </span>
                        <span className="small">{a.actorLabel}</span>
                      </span>
                      <span className="when">{fmtDateTime(a.createdAt)}</span>
                    </div>
                  </li>
                ))}
              </ul>
            )}
          </section>
        </div>
      </div>

      <ReverseDialog transfer={t} open={reversing} onClose={() => setReversing(false)} />
    </div>
  );
}

function Step({ tone, title, when, children }: { tone: Tone; title: string; when?: string | null; children?: ReactNode }) {
  return (
    <li>
      <span className={`marker ${tone}`} aria-hidden="true" />
      <div className="head">
        <h3>{title}</h3>
        {when && <span className="when">{fmtDateTime(when)}</span>}
      </div>
      {children && <div className="body small secondary">{children}</div>}
    </li>
  );
}

function Lifecycle({ data, base }: { data: TransferTrace; base: string }) {
  const t = data.transfer;
  const created = data.attempts.find((a) => a.outcome === "CREATED");
  const replays = data.attempts.filter((a) => a.outcome === "REPLAYED");
  const conflicts = data.attempts.filter((a) => a.outcome === "CONFLICT");
  const posting = data.journals.find((j) => j.kind !== "REVERSAL");
  const reversal = data.journals.find((j) => j.kind === "REVERSAL");
  const published = data.events.filter((e) => e.status === "PUBLISHED").length;
  const processed = data.events.filter((e) => e.consumer).length;

  return (
    <ol className="timeline">
      <Step tone="info" title="Request accepted" when={created?.receivedAt ?? t.createdAt}>
        By {created?.actorName ?? t.createdByName} with key <span className="mono">{t.idempotencyKey}</span>.
        {replays.length > 0 && ` Replayed ${replays.length}× with the same key and request: no extra posting.`}
        {conflicts.length > 0 && ` ${conflicts.length} request(s) reused the key with different terms and were rejected.`}
      </Step>
      {data.riskCase ? (
        <Step
          tone={data.riskCase.status === "APPROVED" ? "ok" : data.riskCase.status === "OPEN" ? "warn" : "bad"}
          title={
            data.riskCase.status === "OPEN"
              ? "Held for risk review"
              : data.riskCase.status === "APPROVED"
                ? "Approved after review"
                : data.riskCase.status === "AUTO_REJECTED"
                  ? "Rejected by a blocking rule"
                  : "Rejected by reviewer"
          }
          when={data.riskCase.decidedAt ?? data.riskCase.createdAt}
        >
          {data.riskCase.findings.map((f) => f.rule).join(", ")}
          {data.riskCase.decidedByName && ` · ${data.riskCase.decidedByName}`}
          {data.riskCase.outcomeDetail && ` · ${data.riskCase.outcomeDetail}`}
        </Step>
      ) : (
        t.kind === "TRANSFER" && <Step tone="ok" title="Risk rules passed" when={t.createdAt}>No rule required review.</Step>
      )}
      {data.hold && (
        <Step
          tone={data.hold.status === "ACTIVE" ? "warn" : data.hold.status === "CAPTURED" ? "ok" : "muted"}
          title={data.hold.status === "ACTIVE" ? "Funds held" : data.hold.status === "CAPTURED" ? "Hold captured by posting" : "Hold released"}
          when={data.hold.resolvedAt ?? data.hold.createdAt}
        >
          <Money minor={data.hold.amountMinor} scale={t.scale} currency={t.currency} /> reserved on the source account.
        </Step>
      )}
      {(t.state === "FAILED" || (t.state === "REJECTED" && !data.riskCase)) && (
        <Step tone="bad" title="Not posted" when={t.updatedAt}>
          <span className="mono">{t.failureCode}</span> {t.failureDetail}
        </Step>
      )}
      {posting && (
        <Step tone="ok" title="Journal posted" when={posting.postedAt}>
          <span className="mono">{posting.reference}</span>: debit {t.source.code}, credit {t.destination.code}. Balanced.
        </Step>
      )}
      {reversal && (
        <Step tone="rev" title="Reversed" when={reversal.postedAt}>
          Compensating journal <span className="mono">{reversal.reference}</span> by {reversal.createdByName}.
        </Step>
      )}
      {data.events.length > 0 && (
        <Step
          tone={published === data.events.length && processed === data.events.length ? "ok" : data.events.some((e) => e.status === "DEAD") ? "bad" : "warn"}
          title={processed === data.events.length ? "Events delivered" : published === data.events.length ? "Events published, awaiting consumer" : "Events waiting in outbox"}
        >
          {published}/{data.events.length} published, {processed}/{data.events.length} processed by the receipt consumer.{" "}
          <Link to={`${base}/events`}>Event pipeline</Link>
        </Step>
      )}
      {data.reconciliation && data.reconciliation.status === "MATCHED" && (
        <Step tone="ok" title={`Matched to statement (${(data.reconciliation.method ?? "").toLowerCase()})`} when={data.reconciliation.matchedAt}>
          {data.reconciliation.importFileName} line {data.reconciliation.lineNo}
          {data.reconciliation.matchedByName && ` · ${data.reconciliation.matchedByName}`}
          {data.reconciliation.reason && ` · “${data.reconciliation.reason}”`}
        </Step>
      )}
    </ol>
  );
}

function ReverseDialog({ transfer, open, onClose }: { transfer: Transfer; open: boolean; onClose: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [reason, setReason] = useState("");
  const [touched, setTouched] = useState(false);
  const reverse = useMutation({
    mutationFn: () => api<Transfer>(path(`/transfers/${transfer.id}/reverse`), { method: "POST", body: { reason: reason.trim() } }),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["transfer", ws.workspaceId, transfer.id] });
      void qc.invalidateQueries({ queryKey: ["transfers", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      toast.show("ok", `${transfer.reference} reversed`, "A compensating journal restored both balances.");
      setReason("");
      onClose();
    },
  });
  const short = reason.trim().length < 5;
  const err = touched && short ? "Give a reason of at least 5 characters." : (fieldErrors(reverse.error).reason ?? null);
  return (
    <Dialog
      open={open}
      onClose={() => {
        reverse.reset();
        onClose();
      }}
      busy={reverse.isPending}
      title={`Reverse ${transfer.reference}`}
      description="Posts a new journal with the opposite lines. The original stays in the ledger; a transfer can be reversed once."
      footer={
        <>
          <button type="button" className="btn" onClick={onClose} disabled={reverse.isPending}>
            Cancel
          </button>
          <button type="submit" form="reverse-form" className="btn danger solid" disabled={reverse.isPending}>
            {reverse.isPending ? "Reversing…" : "Post reversal"}
          </button>
        </>
      }
    >
      <form
        id="reverse-form"
        className="stack"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          setTouched(true);
          if (!short) reverse.mutate();
        }}
      >
        {reverse.error && !fieldErrors(reverse.error).reason && <ProblemCallout error={reverse.error} />}
        <dl className="kv">
          <dt>Debit</dt>
          <dd>
            {transfer.destination.name} <Money minor={transfer.amountMinor} scale={transfer.scale} currency={transfer.currency} />
          </dd>
          <dt>Credit</dt>
          <dd>
            {transfer.source.name} <Money minor={transfer.amountMinor} scale={transfer.scale} currency={transfer.currency} />
          </dd>
        </dl>
        <Field id="rev-reason" label="Reason" error={err} hint="Recorded on the reversal journal and in the audit log.">
          <textarea
            id="rev-reason"
            className="input"
            maxLength={300}
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            onBlur={() => setTouched(true)}
            aria-invalid={!!err}
            aria-describedby={describedBy("rev-reason", true, err)}
            autoFocus
          />
        </Field>
      </form>
    </Dialog>
  );
}
