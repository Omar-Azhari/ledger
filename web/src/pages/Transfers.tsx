import { useEffect, useState } from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { ArrowRight, Download, Plus, Search, ShieldAlert } from "lucide-react";
import { api, qs } from "../api/client";
import type { Page, Transfer } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtDateTime } from "../lib/format";
import { useDebounced } from "../lib/hooks";
import { Empty, Money, PageHeader, Pager, SkeletonRows } from "../ui/primitives";
import { ReconStatus, TransferState } from "../ui/status";
import { ProblemCallout } from "../ui/errors";
import { NewTransferDialog } from "./NewTransfer";

const states = [
  { id: "", label: "All states" },
  { id: "POSTED", label: "Posted" },
  { id: "PENDING_REVIEW", label: "In review" },
  { id: "FAILED", label: "Failed" },
  { id: "REJECTED", label: "Rejected" },
  { id: "REVERSED", label: "Reversed" },
];

export function TransfersPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const [search, setSearch] = useState(params.get("q") ?? "");
  const q = useDebounced(search.trim(), 300);
  const state = params.get("state") ?? "";
  const kind = params.get("kind") ?? "TRANSFER";
  const currency = params.get("currency") ?? "";
  const page = Number(params.get("page") ?? "0") || 0;
  const [creating, setCreating] = useState(params.get("new") === "1");

  const set = (k: string, v: string) => {
    const next = new URLSearchParams(params);
    if (v) next.set(k, v);
    else next.delete(k);
    if (k !== "page") next.delete("page");
    setParams(next, { replace: true });
  };

  useEffect(() => {
    if ((params.get("q") ?? "") !== q) set("q", q);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [q]);

  const filter = { q, state, kind: kind === "ALL" ? "" : kind, currency, page, size: 25, sort: "createdAt", direction: "desc" };
  const transfers = useQuery({
    queryKey: ["transfers", ws.workspaceId, filter],
    queryFn: () => api<Page<Transfer>>(path(`/transfers${qs(filter)}`)),
    placeholderData: (prev) => prev,
    refetchInterval: 20_000,
  });

  const exportHref = path(`/transfers/export.csv${qs({ q, state, kind: kind === "ALL" ? "" : kind, currency })}`);

  return (
    <div className="page">
      <PageHeader
        title="Transfers"
        lede="Every request with its outcome. Failed and rejected transfers are kept for audit; they never touch balances."
        actions={
          <>
            <a className="btn" href={exportHref} download>
              <Download size={15} aria-hidden="true" /> Export CSV
            </a>
            {ws.can("OPERATOR") && (
              <button type="button" className="btn primary" onClick={() => setCreating(true)}>
                <Plus size={16} aria-hidden="true" /> New transfer
              </button>
            )}
          </>
        }
      />
      <section className="panel" aria-label="Transfer list">
        <div className="toolbar" role="search">
          <div className="grow input-affix">
            <span className="lead">
              <Search size={15} aria-hidden="true" />
            </span>
            <label htmlFor="tr-q" className="visually-hidden">
              Search transfers
            </label>
            <input
              id="tr-q"
              className="input"
              placeholder="Search transfers"
              title="Reference, account, memo or idempotency key"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          <label htmlFor="tr-state" className="visually-hidden">
            State
          </label>
          <select id="tr-state" className="select" style={{ width: 140 }} value={state} onChange={(e) => set("state", e.target.value)}>
            {states.map((s) => (
              <option key={s.id} value={s.id}>
                {s.label}
              </option>
            ))}
          </select>
          <label htmlFor="tr-ccy" className="visually-hidden">
            Currency
          </label>
          <select id="tr-ccy" className="select" style={{ width: 130 }} value={currency} onChange={(e) => set("currency", e.target.value)}>
            <option value="">All currencies</option>
            {["USD", "EUR", "GBP"].map((c) => (
              <option key={c}>{c}</option>
            ))}
          </select>
          <label htmlFor="tr-kind" className="visually-hidden">
            Kind
          </label>
          <select id="tr-kind" className="select" style={{ width: 150 }} value={kind} onChange={(e) => set("kind", e.target.value)}>
            <option value="TRANSFER">Transfers</option>
            <option value="FUNDING">Funding</option>
            <option value="ALL">All kinds</option>
          </select>
        </div>
        <div className="table-wrap">
          <table className="data">
            <caption className="visually-hidden">Transfers</caption>
            <thead>
              <tr>
                <th scope="col">Reference</th>
                <th scope="col" className="hide-sm">
                  Route
                </th>
                <th scope="col" className="r">
                  Amount
                </th>
                <th scope="col" className="hide-sm">
                  State
                </th>
                <th scope="col" className="hide-md">
                  Reconciliation
                </th>
                <th scope="col" className="hide-sm">
                  Created
                </th>
              </tr>
            </thead>
            {transfers.isLoading ? (
              <SkeletonRows cols={6} />
            ) : (
              <tbody>
                {(transfers.data?.items ?? []).map((t) => (
                  <tr key={t.id} className="clickable" onClick={() => navigate(`${ws.base}/transfers/${t.id}`)}>
                    <td>
                      <div className="cell-stack">
                        <Link to={`${ws.base}/transfers/${t.id}`} className="ref" onClick={(e) => e.stopPropagation()}>
                          {t.reference}
                        </Link>
                        <span className="sub truncate">{t.memo ?? (t.kind === "FUNDING" ? "Opening funding" : "")}</span>
                        <span className="sub show-sm" style={{ whiteSpace: "normal" }}>
                          {t.source.code} to {t.destination.code}
                        </span>
                      </div>
                    </td>
                    <td className="hide-sm">
                      <span className="row" style={{ gap: 6, flexWrap: "nowrap" }}>
                        <span className="truncate" style={{ maxWidth: 170 }}>
                          {t.source.name}
                        </span>
                        <ArrowRight size={13} className="icon-muted" aria-label="to" />
                        <span className="truncate" style={{ maxWidth: 170 }}>
                          {t.destination.name}
                        </span>
                      </span>
                    </td>
                    <td className="r">
                      <Money minor={t.amountMinor} scale={t.scale} currency={t.currency} />
                      <div className="show-sm" style={{ marginTop: 4 }}>
                        <TransferState state={t.state} />
                      </div>
                    </td>
                    <td className="hide-sm">
                      <span className="row" style={{ gap: 6, flexWrap: "nowrap" }}>
                        <TransferState state={t.state} />
                        {t.risk && t.state !== "PENDING_REVIEW" && (
                          <span title={`Risk case ${t.risk.status.toLowerCase()}`}>
                            <ShieldAlert size={14} className="icon-muted" aria-label={`Risk case ${t.risk.status.toLowerCase()}`} />
                          </span>
                        )}
                      </span>
                      {t.failureCode && <div className="xs muted mono">{t.failureCode}</div>}
                    </td>
                    <td className="hide-md">
                      <ReconStatus value={t.reconciliation} />
                    </td>
                    <td className="hide-sm small muted" style={{ whiteSpace: "nowrap" }}>
                      {fmtDateTime(t.createdAt)}
                      <div className="xs">by {t.createdByName}</div>
                    </td>
                  </tr>
                ))}
              </tbody>
            )}
          </table>
          {transfers.data && transfers.data.total === 0 && (
            <Empty title="No transfers match" actions={ws.can("OPERATOR") ? <button className="btn" onClick={() => setCreating(true)}>New transfer</button> : undefined}>
              {q || state || currency ? "Change the search or filters." : "Submitted transfers appear here with their outcome."}
            </Empty>
          )}
          {transfers.isError && (
            <div className="panel-body">
              <ProblemCallout error={transfers.error} />
            </div>
          )}
        </div>
        {transfers.data && transfers.data.total > 0 && (
          <Pager page={transfers.data.page} size={transfers.data.size} total={transfers.data.total} onPage={(p) => set("page", String(p))} />
        )}
      </section>
      <NewTransferDialog open={creating} onClose={() => setCreating(false)} />
    </div>
  );
}
