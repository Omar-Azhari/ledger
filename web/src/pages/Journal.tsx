import { Fragment, useState } from "react";
import { Link } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { CheckCircle2, ChevronDown, ChevronRight, CircleAlert, RefreshCw, Search } from "lucide-react";
import { api, qs } from "../api/client";
import type { IntegrityReport, Journal, Page } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useScale } from "../app/useCurrencies";
import { fmtDateTime, fmtRelative } from "../lib/format";
import { useDebounced } from "../lib/hooks";
import { Empty, Money, PageHeader, Pager, RefId, SkeletonRows } from "../ui/primitives";
import { JournalCard } from "../ui/JournalCard";
import { ProblemCallout } from "../ui/errors";

export function JournalPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const [search, setSearch] = useState("");
  const q = useDebounced(search.trim(), 300);
  const [kind, setKind] = useState("");
  const [page, setPage] = useState(0);
  const [open, setOpen] = useState<string | null>(null);
  const scaleOf = useScale();

  const integrity = useQuery({
    queryKey: ["integrity", ws.workspaceId],
    queryFn: () => api<IntegrityReport>(path("/integrity")),
  });
  const journals = useQuery({
    queryKey: ["journal", ws.workspaceId, q, kind, page],
    queryFn: () => api<Page<Journal>>(path(`/journal${qs({ q, kind, page, size: 25 })}`)),
    placeholderData: (prev) => prev,
  });

  const r = integrity.data;

  return (
    <div className="page">
      <PageHeader
        title="Journal"
        lede="The append-only book of record. Every journal balances per currency; the database rejects any that does not, and rows can never be updated or deleted."
      />
      <div className="stack">
        <section className="panel" aria-labelledby="tb-h">
          <div className="panel-head">
            <div>
              <h2 id="tb-h">Integrity check</h2>
              <div className="hint">Recomputed from journal lines on request: trial balance, projection drift and orphaned postings.</div>
            </div>
            <div className="row">
              {r && (
                <span className={`badge ${r.healthy ? "ok" : "bad"}`}>
                  {r.healthy ? <CheckCircle2 size={13} aria-hidden="true" /> : <CircleAlert size={13} aria-hidden="true" />}
                  {r.healthy ? "All invariants hold" : "Invariant broken"}
                </span>
              )}
              <button type="button" className="btn sm" onClick={() => void integrity.refetch()} disabled={integrity.isFetching}>
                <RefreshCw size={14} aria-hidden="true" /> {integrity.isFetching ? "Checking…" : "Run check"}
              </button>
            </div>
          </div>
          {integrity.isError && (
            <div className="panel-body">
              <ProblemCallout error={integrity.error} />
            </div>
          )}
          {r && (
            <div className="grid-2" style={{ gap: 0 }}>
              <div className="panel-body" style={{ borderRight: "1px solid var(--line)" }}>
                <dl className="kv">
                  <dt>Journals</dt>
                  <dd className="num">{r.journals.toLocaleString("en-US")}</dd>
                  <dt>Journal lines</dt>
                  <dd className="num">{r.lines.toLocaleString("en-US")}</dd>
                  <dt>Unbalanced journals</dt>
                  <dd className="num" style={r.unbalancedJournals ? { color: "var(--bad-ink)", fontWeight: 600 } : undefined}>
                    {r.unbalancedJournals}
                  </dd>
                  <dt>Projection drift</dt>
                  <dd className="num" style={r.projectionDrift ? { color: "var(--bad-ink)", fontWeight: 600 } : undefined}>
                    {r.projectionDrift} account(s)
                  </dd>
                  <dt>Negative customer balances</dt>
                  <dd className="num">{r.negativeBalances}</dd>
                  <dt>Posted without journal</dt>
                  <dd className="num">{r.orphanPostedTransfers}</dd>
                  <dt>Checked</dt>
                  <dd>{fmtRelative(r.checkedAt)}</dd>
                </dl>
              </div>
              <div className="table-wrap">
                <table className="data">
                  <caption className="visually-hidden">Trial balance by currency</caption>
                  <thead>
                    <tr>
                      <th scope="col">Currency</th>
                      <th scope="col" className="r">
                        Debits
                      </th>
                      <th scope="col" className="r">
                        Credits
                      </th>
                      <th scope="col">Balanced</th>
                    </tr>
                  </thead>
                  <tbody>
                    {r.trialBalance.map((t) => (
                      <tr key={t.currency}>
                        <td className="mono">{t.currency}</td>
                        <td className="r">
                          <Money minor={t.debitsMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                        </td>
                        <td className="r">
                          <Money minor={t.creditsMinor} scale={scaleOf(t.currency)} showCurrency={false} />
                        </td>
                        <td>
                          {t.balanced ? (
                            <span className="row small" style={{ gap: 4 }}>
                              <CheckCircle2 size={14} className="icon-ok" aria-hidden="true" /> Yes
                            </span>
                          ) : (
                            <span className="row small" style={{ gap: 4, color: "var(--bad-ink)" }}>
                              <CircleAlert size={14} aria-hidden="true" /> No
                            </span>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                {r.driftSamples.length > 0 && (
                  <div className="panel-body small" style={{ color: "var(--bad-ink)" }}>
                    Drift on {r.driftSamples.map((d) => d.code).join(", ")}
                  </div>
                )}
              </div>
            </div>
          )}
        </section>

        <section className="panel" aria-label="Journals">
          <div className="toolbar" role="search">
            <div className="grow input-affix">
              <span className="lead">
                <Search size={15} aria-hidden="true" />
              </span>
              <label htmlFor="jr-q" className="visually-hidden">
                Search journals
              </label>
              <input
                id="jr-q"
                className="input"
                placeholder="Search journals"
                title="Journal or transfer reference, or description"
                value={search}
                onChange={(e) => {
                  setSearch(e.target.value);
                  setPage(0);
                }}
              />
            </div>
            <label htmlFor="jr-kind" className="visually-hidden">
              Kind
            </label>
            <select
              id="jr-kind"
              className="select"
              style={{ width: 150 }}
              value={kind}
              onChange={(e) => {
                setKind(e.target.value);
                setPage(0);
              }}
            >
              <option value="">All kinds</option>
              <option value="TRANSFER">Transfer</option>
              <option value="FUNDING">Funding</option>
              <option value="REVERSAL">Reversal</option>
            </select>
          </div>
          <div className="table-wrap">
            <table className="data">
              <caption className="visually-hidden">Journals, newest first</caption>
              <thead>
                <tr>
                  <th scope="col" style={{ width: 40 }}>
                    <span className="visually-hidden">Expand</span>
                  </th>
                  <th scope="col">Journal</th>
                  <th scope="col">Description</th>
                  <th scope="col" className="r">
                    Total
                  </th>
                  <th scope="col" className="hide-sm">
                    Posted
                  </th>
                </tr>
              </thead>
              {journals.isLoading ? (
                <SkeletonRows cols={5} />
              ) : (
                <tbody>
                  {(journals.data?.items ?? []).map((j) => {
                    const expanded = open === j.id;
                    const total = j.totals[0];
                    const scale = scaleOf(total?.currency ?? "");
                    return (
                      <Fragment key={j.id}>
                        <tr className={expanded ? "selected" : ""}>
                          <td>
                            <button
                              type="button"
                              className="btn ghost icon sm"
                              aria-expanded={expanded}
                              aria-controls={`jl-${j.id}`}
                              aria-label={`${expanded ? "Hide" : "Show"} lines of ${j.reference}`}
                              onClick={() => setOpen(expanded ? null : j.id)}
                            >
                              {expanded ? <ChevronDown size={15} aria-hidden="true" /> : <ChevronRight size={15} aria-hidden="true" />}
                            </button>
                          </td>
                          <td>
                            <div className="cell-stack">
                              <RefId value={j.reference} />
                              <span className="sub">
                                {j.kind.charAt(0) + j.kind.slice(1).toLowerCase()} · {j.lines.length} lines
                              </span>
                            </div>
                          </td>
                          <td className="wrap">
                            <span>{j.description}</span>
                            <div className="xs">
                              <Link to={`${ws.base}/transfers/${j.transferId}`}>{j.transferReference}</Link>
                              {j.reversedByReference && <span className="muted"> · reversed by {j.reversedByReference}</span>}
                            </div>
                          </td>
                          <td className="r">{total && <Money minor={total.debitsMinor} scale={scale} currency={total.currency} />}</td>
                          <td className="hide-sm small muted" style={{ whiteSpace: "nowrap" }}>
                            {fmtDateTime(j.postedAt)}
                          </td>
                        </tr>
                        {expanded && (
                          <tr id={`jl-${j.id}`}>
                            <td colSpan={5} style={{ padding: 12, background: "var(--surface-sunken)", height: "auto" }}>
                              <JournalCard journal={j} base={ws.base} scale={scale} showTransfer />
                            </td>
                          </tr>
                        )}
                      </Fragment>
                    );
                  })}
                </tbody>
              )}
            </table>
            {journals.data && journals.data.total === 0 && <Empty title="No journals match">Change the search or kind filter.</Empty>}
            {journals.isError && (
              <div className="panel-body">
                <ProblemCallout error={journals.error} />
              </div>
            )}
          </div>
          {journals.data && journals.data.total > 0 && (
            <Pager page={journals.data.page} size={journals.data.size} total={journals.data.total} onPage={setPage} />
          )}
        </section>
      </div>
    </div>
  );
}
