import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowRight, Check, X } from "lucide-react";
import { api, qs } from "../api/client";
import type { Finding, Page, RiskCase, RiskRules, RuleVersion } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useScale } from "../app/useCurrencies";
import { fmtDateTime, fmtRelative } from "../lib/format";
import { formatMinor, parseMajor, plainMinor } from "../lib/money";
import { Callout, Empty, Field, Loading, Money, PageHeader, Pager, SkeletonRows, Tabs, describedBy } from "../ui/primitives";
import { CaseStatus, SeverityBadge, TransferState } from "../ui/status";
import { ProblemCallout, fieldErrors } from "../ui/errors";
import { useToast } from "../ui/Toast";

export function RiskPage() {
  const [params, setParams] = useSearchParams();
  const tab = (params.get("tab") as "queue" | "rules" | null) ?? "queue";
  return (
    <div className="page">
      <PageHeader
        title="Risk review"
        lede="Rules run before posting. A transfer that needs review holds its funds until a reviewer, who is not the requester, approves or rejects it."
      />
      <section className="panel">
        <Tabs
          label="Risk review sections"
          value={tab}
          onChange={(id) => {
            const next = new URLSearchParams();
            if (id !== "queue") next.set("tab", id);
            setParams(next, { replace: true });
          }}
          tabs={[
            { id: "queue", label: "Review queue" },
            { id: "rules", label: "Rules" },
          ]}
        />
        <div role="tabpanel" id={`panel-${tab}`} aria-labelledby={`tab-${tab}`}>
          {tab === "queue" ? <Queue /> : <Rules />}
        </div>
      </section>
    </div>
  );
}

function Queue() {
  const ws = useWorkspace();
  const path = useWsPath();
  const [params, setParams] = useSearchParams();
  const status = params.get("status") ?? "OPEN";
  const selected = params.get("case");
  const [page, setPage] = useState(0);

  const cases = useQuery({
    queryKey: ["risk-cases", ws.workspaceId, status, page],
    queryFn: () => api<Page<RiskCase>>(path(`/risk/cases${qs({ status: status === "ALL" ? "" : status, page, size: 20 })}`)),
    placeholderData: (prev) => prev,
    refetchInterval: 15_000,
  });

  const items = cases.data?.items ?? [];
  const current = items.find((c) => c.id === selected) ?? null;

  const select = (id: string | null) => {
    const next = new URLSearchParams(params);
    if (id) next.set("case", id);
    else next.delete("case");
    setParams(next, { replace: true });
  };

  useEffect(() => {
    if (!selected && items[0] && window.matchMedia("(min-width: 1101px)").matches) select(items[0].id);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [items.length, selected]);

  return (
    <div className="grid-main-side" style={{ gridTemplateColumns: "minmax(0, 1fr) minmax(0, 420px)", gap: 0 }}>
      <div style={{ borderRight: "1px solid var(--line)", minWidth: 0 }}>
        <div className="toolbar">
          <label htmlFor="rk-status" className="small secondary">
            Status
          </label>
          <select
            id="rk-status"
            className="select"
            style={{ width: 160 }}
            value={status}
            onChange={(e) => {
              const next = new URLSearchParams(params);
              next.set("status", e.target.value);
              next.delete("case");
              setParams(next, { replace: true });
              setPage(0);
            }}
          >
            <option value="OPEN">Open</option>
            <option value="APPROVED">Approved</option>
            <option value="REJECTED">Rejected</option>
            <option value="AUTO_REJECTED">Auto-rejected</option>
            <option value="ALL">All cases</option>
          </select>
          <span className="small muted" style={{ marginLeft: "auto" }}>
            {cases.data ? `${cases.data.total} case${cases.data.total === 1 ? "" : "s"}` : ""}
          </span>
        </div>
        <div className="table-wrap">
          <table className="data">
            <caption className="visually-hidden">Risk cases</caption>
            <thead>
              <tr>
                <th scope="col">Transfer</th>
                <th scope="col" className="r">
                  Amount
                </th>
                <th scope="col">Severity</th>
                <th scope="col" className="hide-sm">
                  Raised
                </th>
              </tr>
            </thead>
            {cases.isLoading ? (
              <SkeletonRows cols={4} rows={5} />
            ) : (
              <tbody>
                {items.map((c) => (
                  <tr key={c.id} className={`clickable ${c.id === selected ? "selected" : ""}`} onClick={() => select(c.id)}>
                    <td>
                      <div className="cell-stack">
                        <button
                          type="button"
                          className="ref"
                          style={{ background: "none", border: 0, padding: 0, cursor: "pointer", color: "var(--accent)", textAlign: "left" }}
                          aria-pressed={c.id === selected}
                          onClick={(e) => {
                            e.stopPropagation();
                            select(c.id);
                          }}
                        >
                          {c.transfer.reference}
                        </button>
                        <span className="sub truncate">
                          {c.transfer.source.name} → {c.transfer.destination.name}
                        </span>
                      </div>
                    </td>
                    <td className="r">
                      <Money minor={c.transfer.amountMinor} scale={c.transfer.scale} currency={c.transfer.currency} />
                    </td>
                    <td>
                      <span className="row" style={{ gap: 6 }}>
                        <SeverityBadge severity={c.severity} />
                        {status === "ALL" && <CaseStatus status={c.status} />}
                      </span>
                    </td>
                    <td className="hide-sm small muted">{fmtRelative(c.createdAt)}</td>
                  </tr>
                ))}
              </tbody>
            )}
          </table>
          {cases.data && cases.data.total === 0 && (
            <Empty title={status === "OPEN" ? "Queue is clear" : "No cases"}>
              {status === "OPEN" ? "No transfers are waiting for review. New cases appear here when a rule asks for review." : "No cases with this status."}
            </Empty>
          )}
          {cases.isError && (
            <div className="panel-body">
              <ProblemCallout error={cases.error} />
            </div>
          )}
        </div>
        {cases.data && cases.data.total > cases.data.size && (
          <Pager page={cases.data.page} size={cases.data.size} total={cases.data.total} onPage={setPage} />
        )}
      </div>
      <div style={{ minWidth: 0 }}>
        {current ? (
          <CaseDetail key={current.id} c={current} base={ws.base} onDone={() => select(null)} />
        ) : (
          <div className="empty">
            <div className="title">Select a case</div>
            <p>Choose a case to see its findings, the held amount and the decision options.</p>
          </div>
        )}
      </div>
    </div>
  );
}

function CaseDetail({ c, base, onDone }: { c: RiskCase; base: string; onDone: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [reason, setReason] = useState("");
  const [attempted, setAttempted] = useState<"APPROVE" | "REJECT" | null>(null);
  const t = c.transfer;

  const decide = useMutation({
    mutationFn: (decision: "APPROVE" | "REJECT") =>
      api<RiskCase>(path(`/risk/cases/${c.id}/decision`), { method: "POST", body: { decision, reason: reason.trim() || null } }),
    onSuccess: (_r, decision) => {
      void qc.invalidateQueries({ queryKey: ["risk-cases", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["nav-health", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["transfers", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["transfer", ws.workspaceId, t.id] });
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      toast.show(
        "ok",
        decision === "APPROVE" ? `${t.reference} approved` : `${t.reference} rejected`,
        decision === "APPROVE" ? "Funds re-checked under lock; see the transfer for the posting outcome." : "The hold was released. Nothing was posted.",
      );
      onDone();
    },
  });

  const rejectNeedsReason = attempted === "REJECT" && reason.trim().length < 5;
  const reasonError = rejectNeedsReason ? "A rejection needs a reason of at least 5 characters." : (fieldErrors(decide.error).reason ?? null);
  const open = c.status === "OPEN";

  return (
    <div className="stack" style={{ padding: 16 }}>
      <div className="row between">
        <div>
          <div className="xs muted">Case for</div>
          <Link to={`${base}/transfers/${t.id}`} className="ref" style={{ fontSize: 15 }}>
            {t.reference}
          </Link>
        </div>
        <span className="row">
          <CaseStatus status={c.status} />
          <TransferState state={t.state} />
        </span>
      </div>
      <div style={{ fontSize: 22, fontWeight: 500 }}>
        <Money minor={t.amountMinor} scale={t.scale} currency={t.currency} />
      </div>
      <div className="row small" style={{ gap: 6 }}>
        <Link to={`${base}/accounts/${t.source.id}`}>{t.source.name}</Link>
        <ArrowRight size={13} className="icon-muted" aria-label="to" />
        <Link to={`${base}/accounts/${t.destination.id}`}>{t.destination.name}</Link>
      </div>
      <dl className="kv small">
        <dt>Requested by</dt>
        <dd>
          {t.createdByName}, {fmtDateTime(t.createdAt)}
        </dd>
        <dt>Memo</dt>
        <dd>{t.memo ?? <span className="muted">—</span>}</dd>
        {open && (
          <>
            <dt>Source available</dt>
            <dd>
              <Money minor={c.sourceAvailableMinor} scale={t.scale} currency={t.currency} />
              <div className="xs muted">after the hold for this transfer</div>
            </dd>
          </>
        )}
        <dt>Rules version</dt>
        <dd>v{c.ruleVersion}</dd>
      </dl>

      <div className="stack-sm">
        <h3>Findings</h3>
        {c.findings.map((f: Finding) => (
          <div key={f.rule} className="panel" style={{ boxShadow: "none", padding: "10px 12px" }}>
            <div className="row between">
              <span className="mono small" style={{ fontWeight: 500 }}>
                {f.rule}
              </span>
              <span className="row" style={{ gap: 6 }}>
                <SeverityBadge severity={f.severity} />
                <span className="tag">{f.action === "BLOCK" ? "blocks" : "review"}</span>
              </span>
            </div>
            <p className="small secondary" style={{ marginTop: 4 }}>
              {f.explanation}
            </p>
          </div>
        ))}
      </div>

      {open ? (
        <div className="stack-sm" style={{ borderTop: "1px solid var(--line)", paddingTop: 16 }}>
          <h3>Decision</h3>
          {!c.canDecide ? (
            <Callout tone="warn" title="You cannot decide this case">
              {c.cannotDecideReason}
            </Callout>
          ) : (
            <>
              {decide.error && !fieldErrors(decide.error).reason && <ProblemCallout error={decide.error} />}
              <Field id="decision-reason" label="Reason" hint="Required to reject; recorded on the case and in the audit log." error={reasonError}>
                <textarea
                  id="decision-reason"
                  className="input"
                  maxLength={300}
                  value={reason}
                  onChange={(e) => setReason(e.target.value)}
                  aria-invalid={!!reasonError}
                  aria-describedby={describedBy("decision-reason", true, reasonError)}
                />
              </Field>
              <div className="row">
                <button
                  type="button"
                  className="btn primary"
                  disabled={decide.isPending}
                  onClick={() => {
                    setAttempted("APPROVE");
                    decide.mutate("APPROVE");
                  }}
                >
                  <Check size={15} aria-hidden="true" /> Approve and post
                </button>
                <button
                  type="button"
                  className="btn danger"
                  disabled={decide.isPending}
                  onClick={() => {
                    setAttempted("REJECT");
                    if (reason.trim().length >= 5) decide.mutate("REJECT");
                  }}
                >
                  <X size={15} aria-hidden="true" /> Reject and release
                </button>
              </div>
              <p className="xs muted">Approval re-checks the balance under lock. If funds are no longer available the transfer fails and the hold is released.</p>
            </>
          )}
        </div>
      ) : (
        <div className="stack-sm" style={{ borderTop: "1px solid var(--line)", paddingTop: 16 }}>
          <h3>Outcome</h3>
          <p className="small">
            {c.decidedByName ? `${c.decidedByName}, ${fmtDateTime(c.decidedAt)}` : fmtDateTime(c.decidedAt ?? c.createdAt)}
          </p>
          {c.decisionReason && <p className="small secondary">“{c.decisionReason}”</p>}
          {c.outcomeDetail && <p className="small muted">{c.outcomeDetail}</p>}
        </div>
      )}
    </div>
  );
}

const ruleMeta: { key: keyof RiskRules; title: string; describe: (r: RiskRules, scaleOf: (c: string) => number) => string }[] = [
  {
    key: "largeAmount",
    title: "Large amount",
    describe: (r, s) =>
      `At or above ${Object.entries(r.largeAmount.thresholdMinor)
        .map(([c, v]) => `${formatMinor(v, s(c))} ${c}`)
        .join(", ")}.`,
  },
  {
    key: "velocity",
    title: "Velocity",
    describe: (r) => `More than ${r.velocity.maxTransfers} transfers from one account within ${r.velocity.windowMinutes} minutes.`,
  },
  {
    key: "repeatedFailures",
    title: "Repeated failures",
    describe: (r) => `${r.repeatedFailures.maxFailures} or more failed attempts from one account within ${r.repeatedFailures.windowMinutes} minutes.`,
  },
  {
    key: "newCounterparty",
    title: "New counterparty",
    describe: (r, s) =>
      `First transfer to a destination, at or above ${Object.entries(r.newCounterparty.minAmountMinor)
        .map(([c, v]) => `${formatMinor(v, s(c))} ${c}`)
        .join(", ")}.`,
  },
];

function Rules() {
  const ws = useWorkspace();
  const path = useWsPath();
  const scaleOf = useScale();
  const [editing, setEditing] = useState(false);
  const rules = useQuery({
    queryKey: ["risk-rules", ws.workspaceId],
    queryFn: () => api<{ active: RuleVersion; history: RuleVersion[] }>(path("/risk/rules")),
  });
  if (rules.isError) return <div className="panel-body"><ProblemCallout error={rules.error} /></div>;
  if (!rules.data) return <Loading label="Loading rules" />;
  const active = rules.data.active;
  return (
    <div className="stack" style={{ padding: 16 }}>
      <div className="row between">
        <div>
          <h2>Active rules · version {active.version}</h2>
          <p className="small muted">
            Set by {active.createdByName}, {fmtDateTime(active.createdAt)} · “{active.comment}”
          </p>
        </div>
        {ws.can("ADMIN") && !editing && (
          <button type="button" className="btn" onClick={() => setEditing(true)}>
            Edit rules
          </button>
        )}
      </div>
      {editing ? (
        <RulesEditor current={active.rules} onDone={() => setEditing(false)} />
      ) : (
        <div className="table-wrap panel" style={{ boxShadow: "none" }}>
          <table className="data">
            <caption className="visually-hidden">Active risk rules</caption>
            <thead>
              <tr>
                <th scope="col">Rule</th>
                <th scope="col">Condition</th>
                <th scope="col">Severity</th>
                <th scope="col">Action</th>
              </tr>
            </thead>
            <tbody>
              {ruleMeta.map((m) => {
                const r = active.rules[m.key];
                return (
                  <tr key={m.key}>
                    <td>
                      <div className="cell-stack">
                        <span style={{ fontWeight: 500 }}>{m.title}</span>
                        <span className="sub">{r.enabled ? "Enabled" : "Disabled"}</span>
                      </div>
                    </td>
                    <td className="wrap small">{m.describe(active.rules, scaleOf)}</td>
                    <td>
                      <SeverityBadge severity={r.severity} />
                    </td>
                    <td>
                      <span className="tag">{r.action === "BLOCK" ? "Block" : "Hold for review"}</span>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
      <div className="stack-sm">
        <h3>Version history</h3>
        <ul className="attention panel" style={{ boxShadow: "none" }}>
          {rules.data.history.map((v) => (
            <li key={v.version}>
              <div className="item" style={{ gridTemplateColumns: "56px minmax(0,1fr) auto" }}>
                <span className="mono small">v{v.version}</span>
                <span className="small">
                  {v.comment} <span className="muted">· {v.createdByName}</span>
                </span>
                <span className="when">{fmtDateTime(v.createdAt)}</span>
              </div>
            </li>
          ))}
        </ul>
        <p className="xs muted">Every case records the rules version that raised it. Editing creates a new version; earlier versions are never changed.</p>
      </div>
    </div>
  );
}

function RulesEditor({ current, onDone }: { current: RiskRules; onDone: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const scaleOf = useScale();
  const [draft, setDraft] = useState<RiskRules>(() => structuredClone(current));
  const [amounts, setAmounts] = useState<Record<string, string>>(() => {
    const out: Record<string, string> = {};
    for (const [c, v] of Object.entries(current.largeAmount.thresholdMinor)) out[`large.${c}`] = plainMinor(v, scaleOf(c));
    for (const [c, v] of Object.entries(current.newCounterparty.minAmountMinor)) out[`new.${c}`] = plainMinor(v, scaleOf(c));
    return out;
  });
  const [comment, setComment] = useState("");

  const amountErrors: Record<string, string> = {};
  const built: RiskRules = structuredClone(draft);
  for (const [k, text] of Object.entries(amounts)) {
    const [group, ccy] = k.split(".") as ["large" | "new", string];
    const p = parseMajor(text, scaleOf(ccy));
    if (!p.ok) amountErrors[k] = p.error;
    else if (group === "large") built.largeAmount.thresholdMinor[ccy] = p.minor;
    else built.newCounterparty.minAmountMinor[ccy] = p.minor;
  }
  const commentError = comment.trim().length < 5 ? "Describe the change in at least 5 characters." : null;

  const save = useMutation({
    mutationFn: () => api(path("/risk/rules"), { method: "PUT", body: { rules: built, comment: comment.trim() } }),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: ["risk-rules", ws.workspaceId] });
      toast.show("ok", "New rules version saved", "It applies to transfers submitted from now on.");
      onDone();
    },
  });
  const [tried, setTried] = useState(false);

  const setRule = <K extends keyof RiskRules>(key: K, patch: Partial<RiskRules[K]>) =>
    setDraft((d) => ({ ...d, [key]: { ...d[key], ...patch } }));

  return (
    <form
      className="stack"
      noValidate
      onSubmit={(e) => {
        e.preventDefault();
        setTried(true);
        if (!commentError && Object.keys(amountErrors).length === 0) save.mutate();
      }}
    >
      {save.error && <ProblemCallout error={save.error} />}
      {ruleMeta.map((m) => {
        const r = draft[m.key];
        return (
          <fieldset key={m.key} className="panel" style={{ boxShadow: "none", padding: 14, margin: 0 }}>
            <legend className="visually-hidden">{m.title}</legend>
            <div className="row between">
              <label className="row" style={{ gap: 8, fontWeight: 600 }}>
                <input type="checkbox" checked={r.enabled} onChange={(e) => setRule(m.key, { enabled: e.target.checked } as never)} />
                {m.title}
              </label>
              <span className="row">
                <label htmlFor={`${m.key}-sev`} className="visually-hidden">
                  {m.title} severity
                </label>
                <select id={`${m.key}-sev`} className="select" style={{ width: 120 }} value={r.severity} onChange={(e) => setRule(m.key, { severity: e.target.value } as never)}>
                  <option value="LOW">Low</option>
                  <option value="MEDIUM">Medium</option>
                  <option value="HIGH">High</option>
                </select>
                <label htmlFor={`${m.key}-act`} className="visually-hidden">
                  {m.title} action
                </label>
                <select id={`${m.key}-act`} className="select" style={{ width: 160 }} value={r.action} onChange={(e) => setRule(m.key, { action: e.target.value } as never)}>
                  <option value="REVIEW">Hold for review</option>
                  <option value="BLOCK">Block</option>
                </select>
              </span>
            </div>
            <div className="field-row" style={{ marginTop: 12 }}>
              {m.key === "largeAmount" &&
                Object.keys(draft.largeAmount.thresholdMinor).map((c) => (
                  <AmountInput key={c} id={`large.${c}`} label={`Threshold ${c}`} ccy={c} value={amounts[`large.${c}`] ?? ""} error={amountErrors[`large.${c}`]} onChange={(v) => setAmounts((a) => ({ ...a, [`large.${c}`]: v }))} />
                ))}
              {m.key === "newCounterparty" &&
                Object.keys(draft.newCounterparty.minAmountMinor).map((c) => (
                  <AmountInput key={c} id={`new.${c}`} label={`Minimum ${c}`} ccy={c} value={amounts[`new.${c}`] ?? ""} error={amountErrors[`new.${c}`]} onChange={(v) => setAmounts((a) => ({ ...a, [`new.${c}`]: v }))} />
                ))}
              {m.key === "velocity" && (
                <>
                  <NumberInput id="vel-max" label="Max transfers" value={draft.velocity.maxTransfers} min={1} max={1000} onChange={(n) => setRule("velocity", { maxTransfers: n })} />
                  <NumberInput id="vel-win" label="Window (minutes)" value={draft.velocity.windowMinutes} min={1} max={1440} onChange={(n) => setRule("velocity", { windowMinutes: n })} />
                </>
              )}
              {m.key === "repeatedFailures" && (
                <>
                  <NumberInput id="rf-max" label="Failures" value={draft.repeatedFailures.maxFailures} min={1} max={1000} onChange={(n) => setRule("repeatedFailures", { maxFailures: n })} />
                  <NumberInput id="rf-win" label="Window (minutes)" value={draft.repeatedFailures.windowMinutes} min={1} max={1440} onChange={(n) => setRule("repeatedFailures", { windowMinutes: n })} />
                </>
              )}
            </div>
          </fieldset>
        );
      })}
      <Field id="rules-comment" label="Change note" error={tried ? commentError : null} hint="Shown in the version history.">
        <input
          id="rules-comment"
          className="input"
          maxLength={200}
          value={comment}
          onChange={(e) => setComment(e.target.value)}
          aria-invalid={tried && !!commentError}
          aria-describedby={describedBy("rules-comment", true, tried ? commentError : null)}
        />
      </Field>
      <div className="row">
        <button type="submit" className="btn primary" disabled={save.isPending}>
          {save.isPending ? "Saving…" : "Save as new version"}
        </button>
        <button type="button" className="btn" onClick={onDone} disabled={save.isPending}>
          Cancel
        </button>
      </div>
    </form>
  );
}

function AmountInput({ id, label, ccy, value, error, onChange }: { id: string; label: string; ccy: string; value: string; error?: string; onChange: (v: string) => void }) {
  const domId = id.replace(".", "-");
  return (
    <Field id={domId} label={label} error={error ?? null}>
      <div className="input-affix">
        <input id={domId} className="input num" inputMode="decimal" value={value} onChange={(e) => onChange(e.target.value)} aria-invalid={!!error} aria-describedby={describedBy(domId, null, error)} />
        <span className="affix">{ccy}</span>
      </div>
    </Field>
  );
}

function NumberInput({ id, label, value, min, max, onChange }: { id: string; label: string; value: number; min: number; max: number; onChange: (n: number) => void }) {
  return (
    <Field id={id} label={label}>
      <input
        id={id}
        className="input num"
        type="number"
        min={min}
        max={max}
        value={value}
        onChange={(e) => onChange(Math.max(min, Math.min(max, Number(e.target.value) || min)))}
      />
    </Field>
  );
}

