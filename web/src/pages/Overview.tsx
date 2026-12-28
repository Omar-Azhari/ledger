import { useState } from "react";
import { Link } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { CheckCircle2, CircleAlert, FileWarning, RadioTower, ShieldAlert, Scale } from "lucide-react";
import { api, qs } from "../api/client";
import type { Overview } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtDate, fmtDateTime, fmtRelative, utcDay } from "../lib/format";
import { formatMinor } from "../lib/money";
import { Callout, Loading, Money, PageHeader, Segmented } from "../ui/primitives";
import { VolumeChart } from "../ui/VolumeChart";

type Range = "7" | "14" | "30";

export function OverviewPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const [range, setRange] = useState<Range>("30");
  const [currency, setCurrency] = useState<string>(ws.baseCurrency);
  const [view, setView] = useState<"chart" | "table">("chart");

  const from = utcDay(-(Number(range) - 1));
  const to = utcDay(0);
  const q = useQuery({
    queryKey: ["overview", ws.workspaceId, range, currency],
    queryFn: () => api<Overview>(path(`/overview${qs({ from, to, currency })}`)),
    refetchInterval: 30_000,
    placeholderData: (prev) => prev,
  });

  const o = q.data;

  return (
    <div className="page">
      <PageHeader
        title="Overview"
        lede={`${ws.name}. Ledger health, posted volume and items that need an operator.`}
        actions={
          <>
            <Segmented
              label="Date range"
              value={range}
              onChange={setRange}
              options={[
                { id: "7", label: "7 days" },
                { id: "14", label: "14 days" },
                { id: "30", label: "30 days" },
              ]}
            />
            <label htmlFor="ov-ccy" className="visually-hidden">
              Currency
            </label>
            <select id="ov-ccy" className="select" style={{ width: 96 }} value={currency} onChange={(e) => setCurrency(e.target.value)}>
              {(o?.currencies ?? [ws.baseCurrency]).map((c) => (
                <option key={c}>{c}</option>
              ))}
            </select>
          </>
        }
      />

      {q.isError && <Callout tone="bad" title="Overview could not be loaded">{q.error.message}</Callout>}
      {!o && q.isLoading && (
        <div className="panel">
          <Loading label="Loading overview" />
        </div>
      )}

      {o && (
        <div className="stack">
          <section className="metrics lead-wide" aria-label="Totals for the selected range">
            <div className="metric">
              <div className="label">Posted volume</div>
              <div className="value num">
                {formatMinor(o.totals.postedAmountMinor, o.scale)}
                <span className="ccy">{o.currency}</span>
              </div>
              <div className="sub">
                {fmtDate(o.from)} – {fmtDate(o.to)}
              </div>
            </div>
            <div className="metric">
              <div className="label">Posted transfers</div>
              <div className="value num">{o.totals.postedCount.toLocaleString("en-US")}</div>
              <div className="sub">excluding funding</div>
            </div>
            <div className="metric">
              <div className="label">Failed or rejected</div>
              <div className="value num">{o.totals.failedCount.toLocaleString("en-US")}</div>
              <div className="sub">no ledger effect</div>
            </div>
            <div className="metric">
              <div className="label">Held for review</div>
              <div className="value num">{o.totals.heldCount.toLocaleString("en-US")}</div>
              <div className="sub">funds reserved now</div>
            </div>
            <div className="metric">
              <div className="label">Reversed</div>
              <div className="value num">{o.totals.reversedCount.toLocaleString("en-US")}</div>
              <div className="sub">compensating journals</div>
            </div>
          </section>

          <div className="grid-main-side">
            <div className="stack">
              <section className="panel" aria-labelledby="vol-h">
                <div className="panel-head">
                  <div>
                    <h2 id="vol-h">Daily posted volume</h2>
                    <div className="hint">
                      {o.currency} transfers by posting date (UTC). {view === "chart" ? "Hover or focus a day for detail." : ""}
                    </div>
                  </div>
                  <Segmented
                    label="Volume view"
                    value={view}
                    onChange={setView}
                    options={[
                      { id: "chart", label: "Chart" },
                      { id: "table", label: "Table" },
                    ]}
                  />
                </div>
                {view === "chart" ? (
                  <div className="panel-body">
                    {o.volume.every((d) => d.postedCount === 0) ? (
                      <p className="muted" style={{ padding: "48px 0", textAlign: "center" }}>
                        No {o.currency} transfers posted in this range.
                      </p>
                    ) : (
                      <VolumeChart days={o.volume} scale={o.scale} currency={o.currency} />
                    )}
                  </div>
                ) : (
                  <div className="table-wrap" style={{ maxHeight: 300, overflowY: "auto" }}>
                    <table className="data">
                      <caption className="visually-hidden">Daily posted volume in {o.currency}</caption>
                      <thead>
                        <tr>
                          <th scope="col">Date</th>
                          <th scope="col" className="r">
                            Posted ({o.currency})
                          </th>
                          <th scope="col" className="r">
                            Transfers
                          </th>
                          <th scope="col" className="r">
                            Failed or rejected
                          </th>
                        </tr>
                      </thead>
                      <tbody>
                        {[...o.volume].reverse().map((d) => (
                          <tr key={d.day}>
                            <td>{fmtDate(d.day)}</td>
                            <td className="r">
                              <Money minor={d.postedAmountMinor} scale={o.scale} showCurrency={false} />
                            </td>
                            <td className="r num">{d.postedCount}</td>
                            <td className="r num">{d.failedCount}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
                <div className="panel-foot">
                  {o.provenance} Checked {fmtDateTime(o.health.checkedAt)}.
                </div>
              </section>
              <section className="panel" aria-labelledby="att-h">
                <div className="panel-head">
                  <div>
                    <h2 id="att-h">Needs attention</h2>
                    <div className="hint">Open risk cases, statement exceptions, dead events and integrity failures, most severe first.</div>
                  </div>
                </div>
                {o.exceptions.length === 0 ? (
                  <div className="empty">
                    <div className="title">Nothing needs attention</div>
                    <p>No open risk cases, statement exceptions or failed deliveries in this workspace.</p>
                  </div>
                ) : (
                  <ul className="attention">
                    {o.exceptions.slice(0, 12).map((e, i) => (
                      <li key={`${e.kind}-${e.targetId ?? i}-${i}`}>
                        <AttentionLink item={e} base={ws.base} />
                      </li>
                    ))}
                  </ul>
                )}
                {o.exceptions.length > 12 && (
                  <div className="panel-foot">Showing 12 of {o.exceptions.length}. Open the relevant screen for the rest.</div>
                )}
              </section>
            </div>

            <div className="stack">
              <section className="panel" aria-labelledby="int-h">
                <div className="panel-head">
                  <h2 id="int-h">Ledger integrity</h2>
                  {o.health.ledgerHealthy ? (
                    <span className="badge ok">
                      <CheckCircle2 size={13} aria-hidden="true" /> Balanced
                    </span>
                  ) : (
                    <span className="badge bad">
                      <CircleAlert size={13} aria-hidden="true" /> Check failed
                    </span>
                  )}
                </div>
                <div className="panel-body" style={{ paddingTop: 4, paddingBottom: 4 }}>
                  <ul className="checks">
                    <Check label="Unbalanced journals" value={o.health.unbalancedJournals} />
                    <Check label="Projection drift" value={o.health.projectionDrift} hint="account balances vs journal lines" />
                    <Check label="Outbox events dead" value={o.health.outboxDead} />
                    <Check label="Consumer dead letters" value={o.health.consumerDeadLetters} />
                  </ul>
                </div>
                <div className="panel-foot row between">
                  <span>Checked {fmtRelative(o.health.checkedAt)}</span>
                  <Link to={`${ws.base}/journal`}>Trial balance</Link>
                </div>
              </section>

              <section className="panel" aria-labelledby="pipe-h">
                <div className="panel-head">
                  <h2 id="pipe-h">Event pipeline</h2>
                  <Link to={`${ws.base}/events`} className="small">
                    Open events
                  </Link>
                </div>
                <div className="panel-body">
                  <dl className="kv">
                    <dt>Waiting to publish</dt>
                    <dd className="num">{o.health.outboxPending.toLocaleString("en-US")}</dd>
                    <dt>Processed by consumer</dt>
                    <dd className="num">{o.health.processedEvents.toLocaleString("en-US")}</dd>
                    <dt>Pending review</dt>
                    <dd className="num">{o.health.pendingReview.toLocaleString("en-US")}</dd>
                    <dt>Statement exceptions</dt>
                    <dd className="num">{o.health.reconciliationExceptions.toLocaleString("en-US")}</dd>
                  </dl>
                </div>
              </section>
            </div>
          </div>

        </div>
      )}
    </div>
  );
}

function Check({ label, value, hint }: { label: string; value: number; hint?: string }) {
  return (
    <li>
      <span className="name">
        {value === 0 ? <CheckCircle2 size={15} className="icon-ok" aria-hidden="true" /> : <CircleAlert size={15} className="icon-bad" aria-hidden="true" />}
        <span>
          {label}
          {hint && <span className="xs muted" style={{ display: "block" }}>{hint}</span>}
        </span>
      </span>
      <span className={`num ${value === 0 ? "muted" : ""}`} style={value ? { color: "var(--bad-ink)", fontWeight: 600 } : undefined}>
        {value}
      </span>
    </li>
  );
}

function AttentionLink({ item, base }: { item: Overview["exceptions"][number]; base: string }) {
  const Icon =
    item.kind === "RISK_REVIEW" ? ShieldAlert : item.kind === "RECONCILIATION" ? FileWarning : item.kind === "INTEGRITY" ? Scale : RadioTower;
  const tone = item.severity === "HIGH" || item.severity === "CRITICAL" ? "icon-bad" : "icon-warn";
  const href =
    item.targetType === "transfer" && item.targetId
      ? `${base}/transfers/${item.targetId}`
      : item.targetType === "statement_import" && item.targetId
        ? `${base}/reconciliation/${item.targetId}`
        : item.targetType === "integrity"
          ? `${base}/journal`
          : `${base}/events`;
  return (
    <Link to={href}>
      <Icon size={16} className={tone} aria-hidden="true" style={{ marginTop: 2 }} />
      <span style={{ minWidth: 0 }}>
        <span className="t" style={{ display: "block" }}>
          {item.title}
        </span>
        {item.detail && <span className="d" style={{ display: "block" }}>{item.detail}</span>}
      </span>
      <span className="when">{fmtRelative(item.at)}</span>
    </Link>
  );
}
