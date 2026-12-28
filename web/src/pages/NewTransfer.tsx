import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowDown, CheckCircle2, CircleAlert, Clock3, RotateCcw } from "lucide-react";
import { api, apiResponse, ApiError, newIdempotencyKey } from "../api/client";
import type { Account, Preview, Transfer } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useDebounced } from "../lib/hooks";
import { formatMinor, parseMajor } from "../lib/money";
import { Dialog } from "../ui/Dialog";
import { Callout, Field, Money, RefId, describedBy } from "../ui/primitives";
import { SeverityBadge, TransferState } from "../ui/status";
import { ProblemCallout, fieldErrors } from "../ui/errors";

interface Result {
  transfer: Transfer;
  replayed: boolean;
}

/**
 * New transfer form in a drawer. A live, read-only preview shows the predicted outcome (posting,
 * review, failure) and the risk findings before anything is submitted. Each form instance owns one
 * idempotency key: resubmitting after a timeout or network error reuses it and cannot post twice.
 */
export function NewTransferDialog({ open, onClose, initialSource }: { open: boolean; onClose: () => void; initialSource?: string }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const [source, setSource] = useState(initialSource ?? "");
  const [destination, setDestination] = useState("");
  const [amount, setAmount] = useState("");
  const [memo, setMemo] = useState("");
  const [externalReference, setExternalReference] = useState("");
  const [key, setKey] = useState(() => newIdempotencyKey("ui"));
  const [submitted, setSubmitted] = useState(false);
  const [result, setResult] = useState<Result | null>(null);

  useEffect(() => {
    if (open && initialSource) setSource(initialSource);
  }, [open, initialSource]);

  const accounts = useQuery({
    queryKey: ["accounts", ws.workspaceId, "", "", "", "CUSTOMER"],
    queryFn: () => api<Account[]>(path("/accounts?type=CUSTOMER")),
    enabled: open,
  });
  const usable = useMemo(() => (accounts.data ?? []).filter((a) => a.status !== "CLOSED"), [accounts.data]);
  const src = usable.find((a) => a.id === source);
  const dst = usable.find((a) => a.id === destination);
  const scale = src?.scale ?? 2;
  const currency = src?.currency ?? "";
  const parsed = parseMajor(amount, scale);

  const previewInput = useDebounced(
    src && dst && parsed.ok ? { sourceAccountId: src.id, destinationAccountId: dst.id, currency, amountMinor: parsed.minor } : null,
    300,
  );
  const preview = useQuery({
    queryKey: ["preview", ws.workspaceId, previewInput],
    queryFn: () => api<Preview>(path("/transfers/preview"), { method: "POST", body: previewInput }),
    enabled: open && previewInput !== null && !result,
    staleTime: 0,
  });

  const create = useMutation({
    mutationFn: async () => {
      if (!src || !dst || !parsed.ok) throw new Error("Complete the form first.");
      const r = await apiResponse<Transfer>(path("/transfers"), {
        method: "POST",
        headers: { "Idempotency-Key": key },
        body: {
          sourceAccountId: src.id,
          destinationAccountId: dst.id,
          currency,
          amountMinor: parsed.minor,
          memo: memo.trim() || null,
          externalReference: externalReference.trim() || null,
        },
      });
      return { transfer: r.data, replayed: r.headers.get("Idempotent-Replayed") === "true" };
    },
    onSuccess: (r) => {
      setResult(r);
      void qc.invalidateQueries({ queryKey: ["transfers", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["account", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["entries", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["nav-health", ws.workspaceId] });
      void qc.invalidateQueries({ queryKey: ["risk-cases", ws.workspaceId] });
    },
  });

  function reset(keepAccounts: boolean) {
    setResult(null);
    setSubmitted(false);
    setAmount("");
    setMemo("");
    setExternalReference("");
    if (!keepAccounts) {
      setSource(initialSource ?? "");
      setDestination("");
    }
    setKey(newIdempotencyKey("ui"));
    create.reset();
  }

  const fe = fieldErrors(create.error);
  const sourceError = submitted && !src ? "Choose the account to debit." : (fe.sourceAccountId ?? null);
  const destError =
    submitted && !dst
      ? "Choose the account to credit."
      : src && dst && src.id === dst.id
        ? "Source and destination must be different accounts."
        : dst && src && dst.currency !== src.currency
          ? `Destination holds ${dst.currency}; this transfer is in ${src.currency}.`
          : (fe.destinationAccountId ?? null);
  const amountError = (submitted || amount !== "") && !parsed.ok ? parsed.error : (fe.amountMinor ?? null);
  const refError = externalReference && !/^[A-Za-z0-9._/-]{1,40}$/.test(externalReference) ? "Use up to 40 letters, digits or . _ / -" : (fe.externalReference ?? null);
  const formValid = !!src && !!dst && parsed.ok && !destError && !refError;

  // A network failure or 5xx leaves the outcome unknown; the same key makes a retry safe.
  const retryable = create.error instanceof ApiError && (create.error.status === 0 || create.error.status >= 500);

  const close = () => {
    if (result) reset(false);
    onClose();
  };

  return (
    <Dialog
      open={open}
      onClose={close}
      variant="drawer"
      busy={create.isPending}
      title={result ? "Transfer submitted" : "New transfer"}
      description={result ? undefined : "Moves simulated funds between two customer accounts in the same currency."}
      footer={
        result ? (
          <>
            <button type="button" className="btn" onClick={() => reset(true)}>
              New transfer
            </button>
            <Link className="btn primary" to={`${ws.base}/transfers/${result.transfer.id}`} onClick={close}>
              Open trace
            </Link>
          </>
        ) : (
          <>
            <button type="button" className="btn" onClick={close} disabled={create.isPending}>
              Cancel
            </button>
            <button type="submit" form="transfer-form" className="btn primary" disabled={create.isPending}>
              {create.isPending ? "Submitting…" : retryable ? "Retry with same key" : "Submit transfer"}
            </button>
          </>
        )
      }
    >
      {result ? (
        <ResultView result={result} />
      ) : (
        <form
          id="transfer-form"
          className="stack"
          noValidate
          onSubmit={(e) => {
            e.preventDefault();
            setSubmitted(true);
            if (formValid) create.mutate();
          }}
        >
          {create.error && !Object.keys(fe).length && (
            <ProblemCallout error={create.error} title={retryable ? "Outcome unknown. Retrying is safe." : undefined} />
          )}
          <Field id="tr-source" label="From" error={sourceError}>
            <select
              id="tr-source"
              className="select"
              value={source}
              onChange={(e) => setSource(e.target.value)}
              aria-invalid={!!sourceError}
              aria-describedby={describedBy("tr-source", null, sourceError)}
            >
              <option value="">Select source account</option>
              {usable.map((a) => (
                <option key={a.id} value={a.id} disabled={a.status !== "ACTIVE"}>
                  {a.name} · {a.code} · {formatMinor(a.availableMinor, a.scale)} {a.currency} available{a.status !== "ACTIVE" ? " (frozen)" : ""}
                </option>
              ))}
            </select>
          </Field>
          <div style={{ display: "flex", justifyContent: "center", margin: "-6px 0" }} aria-hidden="true">
            <ArrowDown size={16} className="icon-muted" />
          </div>
          <Field id="tr-dest" label="To" error={destError}>
            <select
              id="tr-dest"
              className="select"
              value={destination}
              onChange={(e) => setDestination(e.target.value)}
              aria-invalid={!!destError}
              aria-describedby={describedBy("tr-dest", null, destError)}
            >
              <option value="">Select destination account</option>
              {usable
                .filter((a) => !src || (a.currency === src.currency && a.id !== src.id))
                .map((a) => (
                  <option key={a.id} value={a.id} disabled={a.status !== "ACTIVE"}>
                    {a.name} · {a.code}
                    {a.status !== "ACTIVE" ? " (frozen)" : ""}
                  </option>
                ))}
            </select>
          </Field>
          <Field id="tr-amount" label="Amount" error={amountError} hint={src ? `In ${currency}, up to ${scale} decimal places.` : "Choose a source account first."}>
            <div className="input-affix">
              <input
                id="tr-amount"
                className="input num"
                inputMode="decimal"
                autoComplete="off"
                placeholder="0.00"
                value={amount}
                onChange={(e) => setAmount(e.target.value)}
                aria-invalid={!!amountError}
                aria-describedby={describedBy("tr-amount", true, amountError)}
              />
              <span className="affix">{currency || "—"}</span>
            </div>
          </Field>
          <div className="field-row">
            <Field id="tr-memo" label="Memo" optional>
              <input id="tr-memo" className="input" maxLength={140} value={memo} onChange={(e) => setMemo(e.target.value)} />
            </Field>
            <Field id="tr-ref" label="External reference" optional error={refError}>
              <input
                id="tr-ref"
                className="input mono"
                maxLength={40}
                value={externalReference}
                onChange={(e) => setExternalReference(e.target.value)}
                aria-invalid={!!refError}
                aria-describedby={describedBy("tr-ref", null, refError)}
              />
            </Field>
          </div>

          <PreviewPanel preview={preview.data} loading={preview.isFetching} error={preview.error} ready={previewInput !== null} currency={currency} />

          <div className="xs muted">
            Idempotency key <span className="mono">{key}</span>
            <br />
            Sent as the <span className="mono">Idempotency-Key</span> header. The same key with the same request returns the original transfer; with a
            different request it is rejected.
          </div>
        </form>
      )}
    </Dialog>
  );
}

function PreviewPanel({ preview, loading, error, ready, currency }: { preview?: Preview; loading: boolean; error: unknown; ready: boolean; currency: string }) {
  if (!ready) {
    return (
      <div className="panel" style={{ boxShadow: "none" }}>
        <div className="panel-body small muted">Choose both accounts and an amount to preview the outcome. Nothing is posted by the preview.</div>
      </div>
    );
  }
  if (error) return <ProblemCallout error={error} title="Preview unavailable" />;
  if (!preview) {
    return (
      <div className="panel" style={{ boxShadow: "none" }}>
        <div className="panel-body small muted" role="status">
          Checking…
        </div>
      </div>
    );
  }
  const outcome = preview.predictedOutcome;
  const tone = outcome === "POSTED" ? "ok" : outcome === "PENDING_REVIEW" ? "warn" : "bad";
  const title =
    outcome === "POSTED"
      ? "Will post immediately"
      : outcome === "PENDING_REVIEW"
        ? "Will be held for risk review"
        : outcome === "REJECTED"
          ? "Will be rejected by a blocking rule"
          : "Will fail without moving funds";
  return (
    <section className="panel" style={{ boxShadow: "none", opacity: loading ? 0.7 : 1 }} aria-live="polite" aria-label="Preview">
      <div className="panel-head" style={{ minHeight: 44 }}>
        <span className="row" style={{ gap: 8, fontWeight: 600 }}>
          {tone === "ok" ? <CheckCircle2 size={16} className="icon-ok" aria-hidden="true" /> : tone === "warn" ? <Clock3 size={16} className="icon-warn" aria-hidden="true" /> : <CircleAlert size={16} className="icon-bad" aria-hidden="true" />}
          {title}
        </span>
        <span className="xs muted">preview, not a reservation</span>
      </div>
      <div className="panel-body stack-sm">
        <dl className="kv">
          <dt>Available now</dt>
          <dd>
            <Money minor={preview.sourceAvailableMinor} scale={preview.scale} currency={currency} />
          </dd>
          <dt>Available after</dt>
          <dd>
            <Money minor={preview.sourceAvailableAfterMinor} scale={preview.scale} currency={currency} />
            {outcome === "PENDING_REVIEW" && <span className="xs muted"> · amount held until decided</span>}
          </dd>
        </dl>
        {preview.problems.length > 0 && (
          <ul className="stack-sm" style={{ margin: 0, paddingLeft: 18 }}>
            {preview.problems.map((p) => (
              <li key={p.code + (p.field ?? "")} className="small" style={{ color: "var(--bad-ink)" }}>
                {p.message} <span className="mono xs muted">{p.code}</span>
              </li>
            ))}
          </ul>
        )}
        {preview.riskFindings.length > 0 && (
          <div className="stack-sm">
            <div className="small" style={{ fontWeight: 500 }}>
              Risk findings
            </div>
            {preview.riskFindings.map((f) => (
              <div key={f.rule} className="row small" style={{ alignItems: "flex-start", flexWrap: "nowrap" }}>
                <SeverityBadge severity={f.severity} />
                <span>
                  <span className="mono xs">{f.rule}</span> · {f.explanation}
                </span>
              </div>
            ))}
          </div>
        )}
        <p className="xs muted">Balances can change before you submit; the posting transaction re-checks funds and rules under lock.</p>
      </div>
    </section>
  );
}

function ResultView({ result }: { result: Result }) {
  const t = result.transfer;
  return (
    <div className="stack">
      {result.replayed && (
        <Callout tone="info" title="Replayed: this key was already used for the same request">
          No new posting was made. This is the original transfer.
        </Callout>
      )}
      {t.state === "POSTED" && (
        <Callout tone="ok" title="Posted">
          A balanced journal debited {t.source.name} and credited {t.destination.name}.
        </Callout>
      )}
      {t.state === "PENDING_REVIEW" && (
        <Callout tone="warn" title="Held for risk review">
          The amount is reserved on {t.source.name} and nothing is posted until a reviewer approves. A reviewer other than you must decide.
        </Callout>
      )}
      {(t.state === "FAILED" || t.state === "REJECTED") && (
        <Callout tone="bad" title={t.state === "FAILED" ? "Failed: no funds moved" : "Rejected by a blocking rule"}>
          {t.failureDetail ?? t.failureCode}
        </Callout>
      )}
      <dl className="kv">
        <dt>Reference</dt>
        <dd>
          <RefId value={t.reference} copy />
        </dd>
        <dt>State</dt>
        <dd>
          <TransferState state={t.state} />
        </dd>
        <dt>Amount</dt>
        <dd>
          <Money minor={t.amountMinor} scale={t.scale} currency={t.currency} />
        </dd>
        <dt>From</dt>
        <dd>
          {t.source.name} <span className="mono xs muted">{t.source.code}</span>
        </dd>
        <dt>To</dt>
        <dd>
          {t.destination.name} <span className="mono xs muted">{t.destination.code}</span>
        </dd>
        <dt>Idempotency key</dt>
        <dd className="mono small">{t.idempotencyKey}</dd>
      </dl>
      {t.state === "FAILED" && (
        <p className="small muted row" style={{ gap: 6 }}>
          <RotateCcw size={14} aria-hidden="true" /> A failed transfer keeps its key. Start a new transfer to try again with a new key.
        </p>
      )}
    </div>
  );
}
