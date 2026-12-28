import { useMemo, useState } from "react";
import { Link, useParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { CheckCircle2 } from "lucide-react";
import { api } from "../api/client";
import type { Candidate, ImportDetail, StatementLine } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useScale } from "../app/useCurrencies";
import { fmtDate, fmtDateTime, titleCase } from "../lib/format";
import { toBigInt } from "../lib/money";
import { Dialog } from "../ui/Dialog";
import { Badge, Callout, Empty, Field, Loading, Money, PageHeader, RefId, Tabs, describedBy } from "../ui/primitives";
import { ReconStatus } from "../ui/status";
import { ProblemCallout, fieldErrors } from "../ui/errors";
import { useToast } from "../ui/Toast";

type TabId = "exceptions" | "matched" | "dismissed" | "errors" | "ledger";

const codeHelp: Record<string, string> = {
  UNKNOWN_REFERENCE: "No posted transfer has this reference.",
  NOT_POSTED: "The reference exists but that transfer is not posted.",
  DUPLICATE_REFERENCE: "The statement lists this reference more than once.",
  CURRENCY_MISMATCH: "The statement currency differs from the transfer.",
  AMOUNT_MISMATCH: "The amounts differ. The ledger is not adjusted.",
  DATE_OUT_OF_WINDOW: "The value date is outside the matching window.",
  NO_REFERENCE_NO_CANDIDATE: "No reference and no transfer with this amount and date.",
  NO_REFERENCE_SINGLE_CANDIDATE: "No reference. One plausible transfer: confirm it manually.",
  NO_REFERENCE_AMBIGUOUS: "No reference and several plausible transfers. Choose one with a reason.",
};

export function ImportDetailPage() {
  const { importId = "" } = useParams();
  const ws = useWorkspace();
  const path = useWsPath();
  const scaleOf = useScale();
  const [tab, setTab] = useState<TabId>("exceptions");
  const [resolving, setResolving] = useState<StatementLine | null>(null);

  const detail = useQuery({
    queryKey: ["recon-import", ws.workspaceId, importId],
    queryFn: () => api<ImportDetail>(path(`/reconciliation/imports/${importId}`)),
  });

  const lines = useMemo(() => {
    const all = detail.data?.lines ?? [];
    return {
      exceptions: all.filter((l) => l.status === "EXCEPTION"),
      matched: all.filter((l) => l.status === "MATCHED"),
      dismissed: all.filter((l) => l.status === "DISMISSED"),
    };
  }, [detail.data]);

  if (detail.isError) {
    return (
      <div className="page">
        <PageHeader title="Statement" eyebrow={<Link to={`${ws.base}/reconciliation`}>Reconciliation</Link>} />
        <ProblemCallout error={detail.error} />
      </div>
    );
  }
  const d = detail.data;
  if (!d) {
    return (
      <div className="page">
        <div className="panel">
          <Loading label="Loading statement" />
        </div>
      </div>
    );
  }
  const s = d.summary;
  const shown = tab === "exceptions" ? lines.exceptions : tab === "matched" ? lines.matched : tab === "dismissed" ? lines.dismissed : [];

  return (
    <div className="page">
      <PageHeader
        eyebrow={
          <>
            <Link to={`${ws.base}/reconciliation`}>Reconciliation</Link>
            <span aria-hidden="true">/</span>
            <span>Statement</span>
          </>
        }
        title={
          <span className="row" style={{ gap: 10 }}>
            {s.fileName}
            {s.exceptions > 0 ? <Badge tone="warn" dot>{s.exceptions} open</Badge> : <Badge tone="ok" dot>Reconciled</Badge>}
          </span>
        }
        lede={`${s.sourceLabel} · ${s.format} · imported by ${s.importedByName}, ${fmtDateTime(s.createdAt)}${s.periodStart ? ` · value dates ${fmtDate(s.periodStart)} – ${fmtDate(s.periodEnd)}` : ""}`}
      />

      <div className="stack">
        <section className="panel" aria-labelledby="tot-h">
          <div className="panel-head">
            <h2 id="tot-h">Totals</h2>
            <span className="hint mono">sha256 {s.sha256.slice(0, 16)}…</span>
          </div>
          <div className="table-wrap">
            <table className="data">
              <caption className="visually-hidden">Statement totals by currency</caption>
              <thead>
                <tr>
                  <th scope="col">Currency</th>
                  <th scope="col" className="r">
                    Statement
                  </th>
                  <th scope="col" className="r">
                    Matched
                  </th>
                  <th scope="col" className="r">
                    Open exceptions
                  </th>
                  <th scope="col" className="r">
                    Dismissed
                  </th>
                  <th scope="col" className="r">
                    Ledger not on statement
                  </th>
                </tr>
              </thead>
              <tbody>
                {d.totals.map((t) => (
                  <tr key={t.currency}>
                    <td className="mono">{t.currency}</td>
                    <td className="r">
                      <Money minor={t.statementMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                    </td>
                    <td className="r">
                      <Money minor={t.matchedMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                    </td>
                    <td className="r" style={toBigInt(t.exceptionMinor) > 0n ? { color: "var(--warn-ink)", fontWeight: 600 } : undefined}>
                      <Money minor={t.exceptionMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                    </td>
                    <td className="r">
                      <Money minor={t.dismissedMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                    </td>
                    <td className="r">
                      <Money minor={t.ledgerUnmatchedMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <div className="panel-foot">
            {s.rowCount} accepted line(s), {s.errorCount} rejected row(s). Matching never edits the ledger; differences stay visible here.
          </div>
        </section>

        <section className="panel">
          <Tabs
            label="Statement lines"
            value={tab}
            onChange={setTab}
            tabs={[
              { id: "exceptions", label: "Exceptions", count: lines.exceptions.length },
              { id: "matched", label: "Matched", count: lines.matched.length },
              { id: "dismissed", label: "Dismissed", count: lines.dismissed.length },
              { id: "errors", label: "Rejected rows", count: d.rowErrors.length },
              { id: "ledger", label: "Ledger not on statement", count: d.unmatchedLedger.length },
            ]}
          />
          <div role="tabpanel" id={`panel-${tab}`} aria-labelledby={`tab-${tab}`}>
            {tab === "errors" ? (
              d.rowErrors.length === 0 ? (
                <Empty title="No rejected rows">Every row passed the strict schema check.</Empty>
              ) : (
                <div className="table-wrap">
                  <table className="data">
                    <caption className="visually-hidden">Rejected rows</caption>
                    <thead>
                      <tr>
                        <th scope="col">Line</th>
                        <th scope="col">Field</th>
                        <th scope="col">Problem</th>
                      </tr>
                    </thead>
                    <tbody>
                      {d.rowErrors.map((e, i) => (
                        <tr key={i}>
                          <td className="num">{e.lineNo}</td>
                          <td className="mono small">{e.field ?? "—"}</td>
                          <td className="wrap">{e.message}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )
            ) : tab === "ledger" ? (
              d.unmatchedLedger.length === 0 ? (
                <Empty title="Nothing missing">Every posted transfer in the statement period appears on a statement.</Empty>
              ) : (
                <div className="table-wrap">
                  <table className="data">
                    <caption className="visually-hidden">Posted transfers in the period that no statement line matches</caption>
                    <thead>
                      <tr>
                        <th scope="col">Transfer</th>
                        <th scope="col">Route</th>
                        <th scope="col" className="r">
                          Amount
                        </th>
                        <th scope="col">Posted</th>
                      </tr>
                    </thead>
                    <tbody>
                      {d.unmatchedLedger.map((u) => (
                        <tr key={u.transferId}>
                          <td>
                            <Link to={`${ws.base}/transfers/${u.transferId}`} className="ref">
                              {u.reference}
                            </Link>
                          </td>
                          <td className="small mono">
                            {u.sourceCode} → {u.destinationCode}
                          </td>
                          <td className="r">
                            <Money minor={u.amountMinor} scale={scaleOf(u.currency)} currency={u.currency} />
                          </td>
                          <td className="small muted">{fmtDateTime(u.postedAt)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )
            ) : shown.length === 0 ? (
              <Empty title={tab === "exceptions" ? "No open exceptions" : "No lines"}>
                {tab === "exceptions" ? "Every accepted line is matched or dismissed." : "No statement lines in this group."}
              </Empty>
            ) : (
              <div className="table-wrap">
                <table className="data lines-table">
                  <caption className="visually-hidden">Statement lines: {tab}</caption>
                  <thead>
                    <tr>
                      <th scope="col">Line</th>
                      <th scope="col">Value date</th>
                      <th scope="col">Reference</th>
                      <th scope="col" className="hide-md">
                        Description
                      </th>
                      <th scope="col" className="r">
                        Amount
                      </th>
                      <th scope="col">{tab === "exceptions" ? "Exception" : "Resolution"}</th>
                      {tab === "exceptions" && ws.can("OPERATOR") && (
                        <th scope="col">
                          <span className="visually-hidden">Action</span>
                        </th>
                      )}
                    </tr>
                  </thead>
                  <tbody>
                    {shown.map((l) => (
                      <tr key={l.id}>
                        <td className="num muted l-line">{l.lineNo}</td>
                        <td className="small l-date" style={{ whiteSpace: "nowrap" }}>
                          <span className="show-sm muted">Line {l.lineNo} · </span>
                          {fmtDate(l.valueDate)}
                        </td>
                        <td className="l-ref">{l.reference ? <RefId value={l.reference} /> : <span className="muted small">no reference</span>}</td>
                        <td className="hide-md wrap small l-desc">{l.description}</td>
                        <td className="r l-amount">
                          <Money minor={l.amountMinor} scale={scaleOf(l.currency)} currency={l.currency} />
                        </td>
                        <td className="wrap l-status">
                          {l.status === "EXCEPTION" ? (
                            <>
                              <Badge tone="warn">{titleCase(l.exceptionCode ?? "EXCEPTION")}</Badge>
                              <div className="xs muted" style={{ marginTop: 2 }}>
                                {l.exceptionDetail ?? codeHelp[l.exceptionCode ?? ""]}
                              </div>
                            </>
                          ) : l.status === "MATCHED" ? (
                            <>
                              <span className="row" style={{ gap: 6 }}>
                                <ReconStatus value="MATCHED" />
                                <span className="tag">{l.matchMethod === "AUTO" ? "auto" : "manual"}</span>
                                {l.matchedTransferId && (
                                  <Link to={`${ws.base}/transfers/${l.matchedTransferId}`} className="ref small">
                                    {l.matchedTransferReference}
                                  </Link>
                                )}
                              </span>
                              {l.matchMethod === "MANUAL" && (
                                <div className="xs muted" style={{ marginTop: 2 }}>
                                  {l.resolvedByName}: “{l.resolutionNote}”
                                </div>
                              )}
                            </>
                          ) : (
                            <>
                              <ReconStatus value="DISMISSED" />
                              <div className="xs muted" style={{ marginTop: 2 }}>
                                {l.resolvedByName}: “{l.resolutionNote}”
                              </div>
                            </>
                          )}
                        </td>
                        {tab === "exceptions" && ws.can("OPERATOR") && (
                          <td className="r l-action">
                            <button type="button" className="btn sm" onClick={() => setResolving(l)}>
                              Resolve
                            </button>
                          </td>
                        )}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </section>
      </div>

      <ResolveDialog importId={importId} line={resolving} detail={d} onClose={() => setResolving(null)} />
    </div>
  );
}

function ResolveDialog({ importId, line, detail, onClose }: { importId: string; line: StatementLine | null; detail: ImportDetail; onClose: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const scaleOf = useScale();
  const [mode, setMode] = useState<"match" | "dismiss">("match");
  const [transferId, setTransferId] = useState("");
  const [reason, setReason] = useState("");
  const [tried, setTried] = useState(false);

  const candidates: Candidate[] = useMemo(() => {
    if (!line) return [];
    const own = line.candidates ?? [];
    const extra = detail.unmatchedLedger
      .filter((u) => u.currency === line.currency && !own.some((c) => c.transferId === u.transferId))
      .map((u) => ({ ...u }));
    return [...own, ...extra];
  }, [line, detail.unmatchedLedger]);

  const save = useMutation({
    mutationFn: () =>
      mode === "match"
        ? api<ImportDetail>(path(`/reconciliation/lines/${line!.id}/match?importId=${importId}`), { method: "POST", body: { transferId, reason: reason.trim() } })
        : api<ImportDetail>(path(`/reconciliation/lines/${line!.id}/dismiss?importId=${importId}`), { method: "POST", body: { reason: reason.trim() } }),
    onSuccess: (d) => {
      qc.setQueryData(["recon-import", ws.workspaceId, importId], d);
      void qc.invalidateQueries({ queryKey: ["recon-imports", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["nav-health", ws.workspaceId] });
      toast.show("ok", mode === "match" ? `Line ${line!.lineNo} matched` : `Line ${line!.lineNo} dismissed`, "Recorded in the audit log with your reason.");
      close();
    },
  });

  function close() {
    setTransferId("");
    setReason("");
    setTried(false);
    setMode("match");
    save.reset();
    onClose();
  }

  if (!line) return <Dialog open={false} onClose={onClose} title="">{null}</Dialog>;

  const reasonError = tried && reason.trim().length < 5 ? "Give a reason of at least 5 characters." : (fieldErrors(save.error).reason ?? null);
  const pickError = tried && mode === "match" && !transferId ? "Choose the transfer this line settles." : null;
  const picked = candidates.find((c) => c.transferId === transferId);
  const amountDiffers = picked && picked.amountMinor !== line.amountMinor;
  const scale = scaleOf(line.currency);

  return (
    <Dialog
      open={!!line}
      onClose={close}
      wide
      busy={save.isPending}
      title={`Resolve line ${line.lineNo}`}
      description={codeHelp[line.exceptionCode ?? ""] ?? line.exceptionDetail ?? undefined}
      footer={
        <>
          <button type="button" className="btn" onClick={close} disabled={save.isPending}>
            Cancel
          </button>
          <button type="submit" form="resolve-form" className="btn primary" disabled={save.isPending || (mode === "match" && !!amountDiffers)}>
            {save.isPending ? "Saving…" : mode === "match" ? "Match line" : "Dismiss line"}
          </button>
        </>
      }
    >
      <form
        id="resolve-form"
        className="stack"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          setTried(true);
          if (reason.trim().length >= 5 && (mode === "dismiss" || transferId)) save.mutate();
        }}
      >
        <div className="panel" style={{ boxShadow: "none" }}>
          <div className="panel-body">
            <dl className="kv">
              <dt>Statement line</dt>
              <dd>
                {fmtDate(line.valueDate)} · {line.reference ? <RefId value={line.reference} /> : <span className="muted">no reference</span>}
              </dd>
              <dt>Description</dt>
              <dd>{line.description}</dd>
              <dt>Amount</dt>
              <dd>
                <Money minor={line.amountMinor} scale={scale} currency={line.currency} />
              </dd>
            </dl>
          </div>
        </div>

        <div className="segmented" role="radiogroup" aria-label="Resolution">
          <button type="button" role="radio" aria-checked={mode === "match"} aria-pressed={mode === "match"} onClick={() => setMode("match")}>
            Match to a transfer
          </button>
          <button type="button" role="radio" aria-checked={mode === "dismiss"} aria-pressed={mode === "dismiss"} onClick={() => setMode("dismiss")}>
            Dismiss
          </button>
        </div>

        {save.error && !fieldErrors(save.error).reason && <ProblemCallout error={save.error} />}

        {mode === "match" ? (
          <fieldset style={{ border: 0, padding: 0, margin: 0 }} aria-describedby={pickError ? "pick-error" : undefined}>
            <legend className="small" style={{ fontWeight: 500, marginBottom: 6 }}>
              Posted transfer
            </legend>
            {candidates.length === 0 ? (
              <Callout tone="warn">No unmatched posted {line.currency} transfer is available. Dismiss the line if it does not belong to this ledger.</Callout>
            ) : (
              <div className="table-wrap panel" style={{ boxShadow: "none", maxHeight: 280, overflowY: "auto" }}>
                <table className="data">
                  <caption className="visually-hidden">Candidate transfers</caption>
                  <thead>
                    <tr>
                      <th scope="col">
                        <span className="visually-hidden">Select</span>
                      </th>
                      <th scope="col">Transfer</th>
                      <th scope="col" className="r">
                        Amount
                      </th>
                      <th scope="col">Posted</th>
                    </tr>
                  </thead>
                  <tbody>
                    {candidates.map((c, i) => {
                      const same = c.amountMinor === line.amountMinor;
                      const suggested = i < (line.candidates?.length ?? 0);
                      return (
                        <tr key={c.transferId} className={`clickable ${transferId === c.transferId ? "selected" : ""}`} onClick={() => setTransferId(c.transferId)}>
                          <td style={{ width: 40 }}>
                            <input
                              type="radio"
                              name="candidate"
                              aria-label={`Match to ${c.reference}`}
                              checked={transferId === c.transferId}
                              onChange={() => setTransferId(c.transferId)}
                            />
                          </td>
                          <td>
                            <div className="cell-stack">
                              <span className="ref">
                                {c.reference} {suggested && <span className="tag">candidate</span>}
                              </span>
                              <span className="sub mono">
                                {c.sourceCode} → {c.destinationCode}
                              </span>
                            </div>
                          </td>
                          <td className="r">
                            <Money minor={c.amountMinor} scale={scale} currency={c.currency} />
                            {!same && <div className="xs" style={{ color: "var(--warn-ink)" }}>amount differs</div>}
                          </td>
                          <td className="small muted">{fmtDateTime(c.postedAt)}</td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}
            {pickError && (
              <div className="field" style={{ marginTop: 6 }}>
                <div className="error" id="pick-error" role="alert">
                  {pickError}
                </div>
              </div>
            )}
            {amountDiffers && (
              <div style={{ marginTop: 8 }}>
                <Callout tone="warn" title="Amounts differ">
                  A manual match must agree to the minor unit. The ledger is never adjusted to fit a statement: dismiss the line with a reason, or investigate the
                  difference.
                </Callout>
              </div>
            )}
          </fieldset>
        ) : (
          <Callout tone="info">Dismissing records that this line does not correspond to a ledger posting. The line stays visible as dismissed.</Callout>
        )}

        <Field id="resolve-reason" label="Reason" error={reasonError} hint="Required. Stored with the resolution and in the audit log.">
          <textarea
            id="resolve-reason"
            className="input"
            maxLength={300}
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            aria-invalid={!!reasonError}
            aria-describedby={describedBy("resolve-reason", true, reasonError)}
          />
        </Field>
        {mode === "match" && picked && !amountDiffers && (
          <p className="small row" style={{ gap: 6 }}>
            <CheckCircle2 size={14} className="icon-ok" aria-hidden="true" /> {picked.reference} matches the line amount exactly.
          </p>
        )}
      </form>
    </Dialog>
  );
}
