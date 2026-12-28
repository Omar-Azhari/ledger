import { useState } from "react";
import { Link, useParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeftRight, Download, Lock, LockOpen, Plus, XCircle } from "lucide-react";
import { api, newIdempotencyKey, qs } from "../api/client";
import type { Account, Entry, Page, Transfer } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtDateTime } from "../lib/format";
import { formatMinor, parseMajor } from "../lib/money";
import { Dialog } from "../ui/Dialog";
import { Callout, Empty, Field, Loading, Money, PageHeader, Pager, RefId, SkeletonRows, describedBy } from "../ui/primitives";
import { AccountStatus } from "../ui/status";
import { ProblemCallout, fieldErrors } from "../ui/errors";
import { useToast } from "../ui/Toast";
import { NewTransferDialog } from "./NewTransfer";

export function AccountDetailPage() {
  const { accountId = "" } = useParams();
  const ws = useWorkspace();
  const path = useWsPath();
  const [page, setPage] = useState(0);
  const [funding, setFunding] = useState(false);
  const [statusAction, setStatusAction] = useState<"FREEZE" | "UNFREEZE" | "CLOSE" | null>(null);
  const [transferring, setTransferring] = useState(false);

  const account = useQuery({
    queryKey: ["account", ws.workspaceId, accountId],
    queryFn: () => api<Account>(path(`/accounts/${accountId}`)),
  });
  const entries = useQuery({
    queryKey: ["entries", ws.workspaceId, accountId, page],
    queryFn: () => api<Page<Entry>>(path(`/accounts/${accountId}/entries${qs({ page, size: 25 })}`)),
    placeholderData: (prev) => prev,
  });

  const a = account.data;
  if (account.isError) {
    return (
      <div className="page">
        <PageHeader title="Account" eyebrow={<Link to={`${ws.base}/accounts`}>Accounts</Link>} />
        <ProblemCallout error={account.error} />
      </div>
    );
  }
  if (!a) {
    return (
      <div className="page">
        <div className="panel">
          <Loading label="Loading account" />
        </div>
      </div>
    );
  }

  const customer = a.type === "CUSTOMER";
  const admin = ws.can("ADMIN");

  return (
    <div className="page">
      <PageHeader
        eyebrow={
          <>
            <Link to={`${ws.base}/accounts`}>Accounts</Link>
            <span aria-hidden="true">/</span>
            <RefId value={a.code} copy label="account code" />
          </>
        }
        title={
          <span className="row" style={{ gap: 10 }}>
            {a.name} <AccountStatus status={a.status} />
          </span>
        }
        lede={
          customer
            ? `Customer account in ${a.currency}. Credit-normal: credits increase the balance.`
            : `Funding clearing account for ${a.currency}. Debit-normal: its balance is the total of simulated funding issued.`
        }
        actions={
          <>
            {customer && ws.can("OPERATOR") && a.status === "ACTIVE" && (
              <button type="button" className="btn" onClick={() => setTransferring(true)}>
                <ArrowLeftRight size={15} aria-hidden="true" /> New transfer
              </button>
            )}
            {customer && admin && a.status === "ACTIVE" && (
              <button type="button" className="btn primary" onClick={() => setFunding(true)}>
                <Plus size={15} aria-hidden="true" /> Fund account
              </button>
            )}
            {customer && admin && a.status === "ACTIVE" && (
              <button type="button" className="btn" onClick={() => setStatusAction("FREEZE")}>
                <Lock size={15} aria-hidden="true" /> Freeze
              </button>
            )}
            {customer && admin && a.status === "FROZEN" && (
              <button type="button" className="btn" onClick={() => setStatusAction("UNFREEZE")}>
                <LockOpen size={15} aria-hidden="true" /> Unfreeze
              </button>
            )}
            {customer && admin && a.status !== "CLOSED" && (
              <button type="button" className="btn danger" onClick={() => setStatusAction("CLOSE")}>
                <XCircle size={15} aria-hidden="true" /> Close
              </button>
            )}
          </>
        }
      />

      <div className="stack">
        {a.status !== "ACTIVE" && (
          <Callout tone={a.status === "FROZEN" ? "info" : "warn"} title={a.status === "FROZEN" ? "Frozen: no debits or credits are accepted" : "Closed: the account is read-only"}>
            {a.statusReason ? `Reason: ${a.statusReason}. ` : ""}Changed {fmtDateTime(a.statusChangedAt)}.
          </Callout>
        )}

        <section className="panel balance-strip" aria-label="Balances">
          <div>
            <div className="label">Posted balance</div>
            <div className="value">
              <Money minor={a.postedMinor} scale={a.scale} currency={a.currency} />
            </div>
            <div className="xs muted">sum of posted journal lines</div>
          </div>
          <div>
            <div className="label">Held</div>
            <div className="value">
              <Money minor={a.heldMinor} scale={a.scale} currency={a.currency} />
            </div>
            <div className="xs muted">reserved by transfers in review</div>
          </div>
          <div>
            <div className="label">Available</div>
            <div className="value">
              <Money minor={a.availableMinor} scale={a.scale} currency={a.currency} />
            </div>
            <div className="xs muted">posted minus held</div>
          </div>
        </section>

        <section className="panel" aria-labelledby="entries-h">
          <div className="panel-head">
            <div>
              <h2 id="entries-h">Entries</h2>
              <div className="hint">Journal lines on this account, newest first, with the running posted balance.</div>
            </div>
            <a className="btn sm" href={path(`/accounts/${accountId}/entries.csv`)} download>
              <Download size={14} aria-hidden="true" /> Export CSV
            </a>
          </div>
          <div className="table-wrap">
            <table className="data">
              <caption className="visually-hidden">Entries for {a.name}</caption>
              <thead>
                <tr>
                  <th scope="col">Posted</th>
                  <th scope="col">Description</th>
                  <th scope="col" className="hide-sm">
                    Journal
                  </th>
                  <th scope="col" className="r">
                    Debit
                  </th>
                  <th scope="col" className="r">
                    Credit
                  </th>
                  <th scope="col" className="r">
                    Balance
                  </th>
                </tr>
              </thead>
              {entries.isLoading ? (
                <SkeletonRows cols={6} />
              ) : (
                <tbody>
                  {(entries.data?.items ?? []).map((e) => (
                    <tr key={e.lineId}>
                      <td className="small muted" style={{ whiteSpace: "nowrap" }}>
                        {fmtDateTime(e.postedAt)}
                      </td>
                      <td className="wrap">
                        <div className="cell-stack" style={{ padding: 0 }}>
                          <Link to={`${ws.base}/transfers/${e.transferId}`} className="row-link">
                            {e.description}
                          </Link>
                          <span className="sub">
                            {e.counterpartyName ? `${e.side === "DEBIT" ? "to" : "from"} ${e.counterpartyName}` : ""}
                            {e.counterpartyCode ? ` · ${e.counterpartyCode}` : ""}
                          </span>
                        </div>
                      </td>
                      <td className="hide-sm">
                        <span className="row" style={{ gap: 6 }}>
                          <RefId value={e.journalReference} />
                          {e.journalKind === "REVERSAL" && <span className="tag">reversal</span>}
                          {e.journalKind === "FUNDING" && <span className="tag">funding</span>}
                        </span>
                      </td>
                      <td className="r">{e.debitMinor ? <Money minor={e.debitMinor} scale={a.scale} showCurrency={false} /> : ""}</td>
                      <td className="r">{e.creditMinor ? <Money minor={e.creditMinor} scale={a.scale} showCurrency={false} /> : ""}</td>
                      <td className="r" style={{ fontWeight: 500 }}>
                        <Money minor={e.runningMinor} scale={a.scale} showCurrency={false} />
                      </td>
                    </tr>
                  ))}
                </tbody>
              )}
            </table>
            {entries.data && entries.data.total === 0 && (
              <Empty title="No entries yet">
                {customer && admin ? "Fund the account to post its opening journal." : "Entries appear when a transfer posts to this account."}
              </Empty>
            )}
          </div>
          {entries.data && entries.data.total > entries.data.size && (
            <Pager page={entries.data.page} size={entries.data.size} total={entries.data.total} onPage={setPage} />
          )}
        </section>
      </div>

      <FundDialog account={a} open={funding} onClose={() => setFunding(false)} />
      <StatusDialog account={a} action={statusAction} onClose={() => setStatusAction(null)} />
      <NewTransferDialog open={transferring} onClose={() => setTransferring(false)} initialSource={a.id} />
    </div>
  );
}

function FundDialog({ account, open, onClose }: { account: Account; open: boolean; onClose: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [amount, setAmount] = useState("");
  const [memo, setMemo] = useState("");
  const [touched, setTouched] = useState(false);
  const [key, setKey] = useState(() => newIdempotencyKey("fund"));

  const parsed = parseMajor(amount, account.scale);
  const fund = useMutation({
    mutationFn: () => {
      if (!parsed.ok) throw new Error(parsed.error);
      return api<Transfer>(path(`/accounts/${account.id}/fund`), {
        method: "POST",
        headers: { "Idempotency-Key": key },
        body: { amountMinor: parsed.minor, memo: memo.trim() || null },
      });
    },
    onSuccess: (t) => {
      void qc.invalidateQueries({ queryKey: ["account", ws.workspaceId, account.id] });
      void qc.invalidateQueries({ queryKey: ["entries", ws.workspaceId, account.id] });
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      toast.show("ok", `Funded ${formatMinor(t.amountMinor, t.scale)} ${t.currency}`, `Opening journal ${t.reference} posted from the clearing account.`);
      setAmount("");
      setMemo("");
      setTouched(false);
      setKey(newIdempotencyKey("fund"));
      onClose();
    },
  });
  const amountError = touched && !parsed.ok ? parsed.error : (fieldErrors(fund.error).amountMinor ?? null);

  return (
    <Dialog
      open={open}
      onClose={onClose}
      busy={fund.isPending}
      title={`Fund ${account.name}`}
      description="Posts a balanced journal: debit the funding clearing account, credit this account. Simulated funds only."
      footer={
        <>
          <button type="button" className="btn" onClick={onClose} disabled={fund.isPending}>
            Cancel
          </button>
          <button type="submit" form="fund-form" className="btn primary" disabled={fund.isPending}>
            {fund.isPending ? "Posting…" : "Post funding"}
          </button>
        </>
      }
    >
      <form
        id="fund-form"
        className="stack"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          setTouched(true);
          if (parsed.ok) fund.mutate();
        }}
      >
        {fund.error && !fieldErrors(fund.error).amountMinor && <ProblemCallout error={fund.error} />}
        <Field id="fund-amount" label="Amount" error={amountError} hint={`Up to ${account.scale} decimal places.`}>
          <div className="input-affix">
            <input
              id="fund-amount"
              className="input num"
              inputMode="decimal"
              autoComplete="off"
              value={amount}
              onChange={(e) => setAmount(e.target.value)}
              onBlur={() => setTouched(true)}
              aria-invalid={!!amountError}
              aria-describedby={describedBy("fund-amount", true, amountError)}
              autoFocus
            />
            <span className="affix">{account.currency}</span>
          </div>
        </Field>
        <Field id="fund-memo" label="Memo" optional>
          <input id="fund-memo" className="input" maxLength={140} value={memo} onChange={(e) => setMemo(e.target.value)} />
        </Field>
        <p className="xs muted">
          Idempotency key <span className="mono">{key}</span>. Retrying this form reuses it, so a double submit posts once.
        </p>
      </form>
    </Dialog>
  );
}

const statusCopy = {
  FREEZE: {
    title: "Freeze account",
    description: "Blocks new debits and credits. Existing balances and history stay intact.",
    confirm: "Freeze account",
  },
  UNFREEZE: {
    title: "Unfreeze account",
    description: "Allows transfers to and from the account again.",
    confirm: "Unfreeze account",
  },
  CLOSE: {
    title: "Close account",
    description: "Permanent. Only an account with a zero posted balance and nothing in review can be closed.",
    confirm: "Close account",
  },
} as const;

function StatusDialog({ account, action, onClose }: { account: Account; action: "FREEZE" | "UNFREEZE" | "CLOSE" | null; onClose: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [reason, setReason] = useState("");
  const [touched, setTouched] = useState(false);
  const copy = action ? statusCopy[action] : statusCopy.FREEZE;

  const change = useMutation({
    mutationFn: () => api<Account>(path(`/accounts/${account.id}/status`), { method: "POST", body: { action, reason: reason.trim() } }),
    onSuccess: (a) => {
      void qc.invalidateQueries({ queryKey: ["account", ws.workspaceId, account.id] });
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      toast.show("ok", `${a.code} is now ${a.status.toLowerCase()}`);
      setReason("");
      setTouched(false);
      onClose();
    },
  });
  const tooShort = reason.trim().length < 5;
  const reasonError = touched && tooShort ? "Give a reason of at least 5 characters. It is recorded in the audit log." : (fieldErrors(change.error).reason ?? null);

  return (
    <Dialog
      open={action !== null}
      onClose={() => {
        change.reset();
        onClose();
      }}
      busy={change.isPending}
      title={`${copy.title}: ${account.code}`}
      description={copy.description}
      footer={
        <>
          <button type="button" className="btn" onClick={onClose} disabled={change.isPending}>
            Cancel
          </button>
          <button type="submit" form="status-form" className={`btn ${action === "CLOSE" ? "danger solid" : "primary"}`} disabled={change.isPending}>
            {change.isPending ? "Saving…" : copy.confirm}
          </button>
        </>
      }
    >
      <form
        id="status-form"
        className="stack"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          setTouched(true);
          if (!tooShort) change.mutate();
        }}
      >
        {change.error && !fieldErrors(change.error).reason && <ProblemCallout error={change.error} />}
        <Field id="status-reason" label="Reason" error={reasonError} hint="Recorded in the audit log with your name.">
          <textarea
            id="status-reason"
            className="input"
            maxLength={200}
            value={reason}
            onChange={(e) => setReason(e.target.value)}
            onBlur={() => setTouched(true)}
            aria-invalid={!!reasonError}
            aria-describedby={describedBy("status-reason", true, reasonError)}
            autoFocus
          />
        </Field>
      </form>
    </Dialog>
  );
}
