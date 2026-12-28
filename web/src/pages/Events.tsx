import { useState } from "react";
import { Link } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { CheckCircle2, CircleAlert, FlaskConical, RotateCcw } from "lucide-react";
import { api, qs } from "../api/client";
import type { ConsumerView, EventView, EventsSummary, Page } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useScale } from "../app/useCurrencies";
import { fmtDateTime, fmtRelative, shortId } from "../lib/format";
import { Badge, Callout, Empty, Loading, Money, PageHeader, Pager, SkeletonRows, Tabs } from "../ui/primitives";
import { EventStatus } from "../ui/status";
import { ProblemCallout } from "../ui/errors";
import { useToast } from "../ui/Toast";

type TabId = "outbox" | "inbox" | "dlq" | "receipts";

const componentLabel: Record<string, string> = {
  "outbox-relay": "Outbox relay",
  "receipt-consumer": "Receipt consumer",
  "integrity-monitor": "Integrity monitor",
};

export function EventsPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [tab, setTab] = useState<TabId>("outbox");

  const summary = useQuery({
    queryKey: ["events-summary", ws.workspaceId],
    queryFn: () => api<EventsSummary>(path("/events/summary")),
    refetchInterval: 5000,
  });
  const consumer = useQuery({
    queryKey: ["events-consumer", ws.workspaceId],
    queryFn: () => api<ConsumerView>(path("/events/consumer")),
    refetchInterval: 8000,
  });

  const poison = useMutation({
    mutationFn: () => api<{ eventId: string }>(path("/events/test/poison"), { method: "POST" }),
    onSuccess: (r) => {
      toast.show("info", "Malformed test message published", `Event ${shortId(r.eventId)} should reach the dead-letter queue after bounded retries.`);
      window.setTimeout(() => {
        void qc.invalidateQueries({ queryKey: ["events-consumer", ws.workspaceId] });
        void qc.invalidateQueries({ queryKey: ["events-summary", ws.workspaceId] });
      }, 4000);
    },
  });

  const s = summary.data;
  const brokerDown = s && !s.broker.reachable;

  return (
    <div className="page">
      <PageHeader
        title="Events"
        lede="Each posting writes its events to an outbox table in the same database transaction. A relay publishes them to Kafka; a consumer writes receipts and ignores duplicates by event id. Delivery is at-least-once; effects happen once."
        actions={
          ws.can("ADMIN") && ws.demoMode ? (
            <button type="button" className="btn" onClick={() => poison.mutate()} disabled={poison.isPending}>
              <FlaskConical size={15} aria-hidden="true" /> {poison.isPending ? "Publishing…" : "Send malformed test message"}
            </button>
          ) : undefined
        }
      />
      {poison.error && (
        <div style={{ marginBottom: 16 }}>
          <ProblemCallout error={poison.error} />
        </div>
      )}
      {summary.isError && <ProblemCallout error={summary.error} />}
      {!s && summary.isLoading && (
        <div className="panel">
          <Loading label="Loading event pipeline" />
        </div>
      )}
      {s && (
        <div className="stack">
          {brokerDown && (
            <Callout tone="warn" title="Kafka broker unreachable: events are queued, not lost">
              Postings keep committing. {s.counts.pending} event(s) wait in the outbox and the relay retries with backoff. They are delivered when the broker
              returns. <span className="mono xs">{s.broker.error}</span>
            </Callout>
          )}

          <section className="metrics" aria-label="Pipeline counts">
            <Metric label="Waiting in outbox" value={s.counts.pending} warn={s.counts.pending > 0} />
            <Metric label="Published" value={s.counts.published} />
            <Metric label="Processed once" value={s.counts.processed} sub={`${s.counts.receipts} receipts written`} />
            <Metric label="Duplicates ignored" value={s.counts.duplicatesSuppressed} sub="same event id seen again" />
            <Metric label="Dead letters" value={s.counts.dead + s.counts.deadLetters} bad={s.counts.dead + s.counts.deadLetters > 0} sub={`${s.counts.dead} outbox · ${s.counts.deadLetters} consumer`} />
          </section>

          <div className="grid-2">
            <section className="panel" aria-labelledby="comp-h">
              <div className="panel-head">
                <h2 id="comp-h">Components</h2>
                <span className="hint">Heartbeats written by each process</span>
              </div>
              <ul className="checks" style={{ padding: "0 16px" }}>
                {s.components.length === 0 && <li className="muted small">No component has reported yet.</li>}
                {s.components.map((c) => {
                  const stale = Date.now() - new Date(c.updatedAt).getTime() > 120_000;
                  const ok = c.healthy && !stale;
                  return (
                    <li key={c.component + c.instance}>
                      <span className="name" style={{ alignItems: "flex-start" }}>
                        {ok ? <CheckCircle2 size={15} className="icon-ok" aria-hidden="true" style={{ marginTop: 2 }} /> : <CircleAlert size={15} className="icon-bad" aria-hidden="true" style={{ marginTop: 2 }} />}
                        <span>
                          <span style={{ fontWeight: 500 }}>{componentLabel[c.component] ?? c.component}</span>
                          <span className="xs muted" style={{ display: "block" }}>
                            {stale ? "No heartbeat for over 2 minutes. " : ""}
                            {c.detail}
                          </span>
                        </span>
                      </span>
                      <span className="xs muted" style={{ whiteSpace: "nowrap" }}>
                        {fmtRelative(c.updatedAt)}
                      </span>
                    </li>
                  );
                })}
              </ul>
            </section>
            <section className="panel" aria-labelledby="broker-h">
              <div className="panel-head">
                <h2 id="broker-h">Broker and consumer lag</h2>
                {s.broker.reachable ? <Badge tone="ok" dot>Reachable</Badge> : <Badge tone="bad" dot>Unreachable</Badge>}
              </div>
              <div className="panel-body stack-sm">
                <dl className="kv">
                  <dt>Bootstrap</dt>
                  <dd className="mono small">{s.broker.bootstrap}</dd>
                  <dt>Consumer group</dt>
                  <dd className="mono small">{s.broker.consumerGroup}</dd>
                  <dt>Total lag</dt>
                  <dd className="num">{s.broker.reachable ? `${s.broker.totalLag} message(s)` : "unknown while unreachable"}</dd>
                  <dt>Checked</dt>
                  <dd>{fmtRelative(s.broker.checkedAt)}</dd>
                </dl>
                {s.broker.partitions.length > 0 && (
                  <div className="table-wrap panel" style={{ boxShadow: "none" }}>
                    <table className="data">
                      <caption className="visually-hidden">Lag by partition</caption>
                      <thead>
                        <tr>
                          <th scope="col">Partition</th>
                          <th scope="col" className="r">
                            End offset
                          </th>
                          <th scope="col" className="r">
                            Committed
                          </th>
                          <th scope="col" className="r">
                            Lag
                          </th>
                        </tr>
                      </thead>
                      <tbody>
                        {s.broker.partitions.map((p) => (
                          <tr key={p.partition}>
                            <td className="num">{p.partition}</td>
                            <td className="r num">{p.endOffset}</td>
                            <td className="r num">{p.committedOffset}</td>
                            <td className="r num" style={p.lag > 0 ? { color: "var(--warn-ink)", fontWeight: 600 } : undefined}>
                              {p.lag}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            </section>
          </div>

          <section className="panel">
            <Tabs
              label="Event views"
              value={tab}
              onChange={setTab}
              tabs={[
                { id: "outbox", label: "Outbox" },
                { id: "inbox", label: "Consumer inbox", count: consumer.data?.inbox.length ?? null },
                { id: "dlq", label: "Dead letters", count: consumer.data ? consumer.data.deadLetters.length : null },
                { id: "receipts", label: "Receipts", count: consumer.data?.receipts.length ?? null },
              ]}
            />
            <div role="tabpanel" id={`panel-${tab}`} aria-labelledby={`tab-${tab}`}>
              {tab === "outbox" && <OutboxTable />}
              {tab !== "outbox" && consumer.isLoading && <Loading />}
              {tab !== "outbox" && consumer.isError && (
                <div className="panel-body">
                  <ProblemCallout error={consumer.error} />
                </div>
              )}
              {tab === "inbox" && consumer.data && <InboxTable data={consumer.data} />}
              {tab === "dlq" && consumer.data && <DeadLetters data={consumer.data} />}
              {tab === "receipts" && consumer.data && <Receipts data={consumer.data} />}
            </div>
          </section>
        </div>
      )}
    </div>
  );
}

function Metric({ label, value, sub, warn, bad }: { label: string; value: number; sub?: string; warn?: boolean; bad?: boolean }) {
  return (
    <div className="metric">
      <div className="label">{label}</div>
      <div className="value num" style={bad ? { color: "var(--bad-ink)" } : warn ? { color: "var(--warn-ink)" } : undefined}>
        {value.toLocaleString("en-US")}
      </div>
      {sub && <div className="sub">{sub}</div>}
    </div>
  );
}

function OutboxTable() {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const [status, setStatus] = useState("");
  const [page, setPage] = useState(0);
  const events = useQuery({
    queryKey: ["outbox", ws.workspaceId, status, page],
    queryFn: () => api<Page<EventView>>(path(`/events/outbox${qs({ status, page, size: 25 })}`)),
    placeholderData: (prev) => prev,
    refetchInterval: 5000,
  });
  const requeue = useMutation({
    mutationFn: (e: EventView) =>
      api<EventView>(path(`/events/outbox/${e.id}/requeue`), {
        method: "POST",
        body: { reason: e.status === "DEAD" ? "Requeued from the Events screen" : "Replayed to demonstrate consumer deduplication" },
      }),
    onSuccess: (e) => {
      void qc.invalidateQueries({ queryKey: ["outbox", ws.workspaceId] });
      toast.show("ok", "Event queued for delivery", `${e.eventType} ${shortId(e.id)} will be published again with the same event id.`);
    },
  });
  return (
    <>
      <div className="toolbar">
        <label htmlFor="ob-status" className="small secondary">
          Status
        </label>
        <select
          id="ob-status"
          className="select"
          style={{ width: 150 }}
          value={status}
          onChange={(e) => {
            setStatus(e.target.value);
            setPage(0);
          }}
        >
          <option value="">All</option>
          <option value="PENDING">Pending</option>
          <option value="PUBLISHED">Published</option>
          <option value="DEAD">Dead</option>
        </select>
        {requeue.error && <span className="small" style={{ color: "var(--bad-ink)" }}>{requeue.error.message}</span>}
      </div>
      <div className="table-wrap">
        <table className="data">
          <caption className="visually-hidden">Outbox events</caption>
          <thead>
            <tr>
              <th scope="col">Event</th>
              <th scope="col">Status</th>
              <th scope="col" className="r">
                Attempts
              </th>
              <th scope="col" className="hide-sm">
                Consumer
              </th>
              <th scope="col" className="hide-md">
                Created
              </th>
              {ws.can("ADMIN") && (
                <th scope="col">
                  <span className="visually-hidden">Action</span>
                </th>
              )}
            </tr>
          </thead>
          {events.isLoading ? (
            <SkeletonRows cols={6} />
          ) : (
            <tbody>
              {(events.data?.items ?? []).map((e) => (
                <tr key={e.id}>
                  <td>
                    <div className="cell-stack">
                      <span className="mono small">{e.eventType}</span>
                      <span className="sub">
                        <span className="mono">{shortId(e.id)}</span>
                        {e.aggregateType === "transfer" && (
                          <>
                            {" · "}
                            <Link to={`${ws.base}/transfers/${e.aggregateId}`}>transfer</Link>
                          </>
                        )}
                      </span>
                    </div>
                  </td>
                  <td>
                    <EventStatus status={e.status} />
                    {e.lastError && e.status !== "PUBLISHED" && (
                      <div className="xs muted truncate" title={e.lastError}>
                        {e.lastError}
                      </div>
                    )}
                  </td>
                  <td className="r num">
                    {e.attempts}
                    {e.publishCount > 1 && <div className="xs muted">published {e.publishCount}×</div>}
                  </td>
                  <td className="hide-sm">
                    {e.consumer ? (
                      <span className="small">
                        processed{e.consumer.duplicateCount > 0 && <span className="muted"> · {e.consumer.duplicateCount} dup.</span>}
                      </span>
                    ) : (
                      <span className="small muted">not yet</span>
                    )}
                  </td>
                  <td className="hide-md small muted" style={{ whiteSpace: "nowrap" }}>
                    {fmtDateTime(e.createdAt)}
                  </td>
                  {ws.can("ADMIN") && (
                    <td className="r">
                      {e.status !== "PENDING" && (
                        <button
                          type="button"
                          className="btn sm"
                          onClick={() => requeue.mutate(e)}
                          disabled={requeue.isPending}
                          title={e.status === "DEAD" ? "Requeue this event" : "Publish again with the same event id"}
                        >
                          <RotateCcw size={13} aria-hidden="true" /> {e.status === "DEAD" ? "Requeue" : "Replay"}
                        </button>
                      )}
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          )}
        </table>
        {events.data && events.data.total === 0 && <Empty title="No events">No outbox events with this status.</Empty>}
      </div>
      {events.data && events.data.total > events.data.size && <Pager page={events.data.page} size={events.data.size} total={events.data.total} onPage={setPage} />}
    </>
  );
}

function InboxTable({ data }: { data: ConsumerView }) {
  if (data.inbox.length === 0) return <Empty title="Nothing processed yet">The consumer records each event id here the first time it applies it.</Empty>;
  return (
    <div className="table-wrap">
      <table className="data">
        <caption className="visually-hidden">Processed events (consumer inbox), most recent first</caption>
        <thead>
          <tr>
            <th scope="col">Event</th>
            <th scope="col">First processed</th>
            <th scope="col" className="hide-sm">
              Last seen
            </th>
            <th scope="col" className="r">
              Duplicates ignored
            </th>
          </tr>
        </thead>
        <tbody>
          {data.inbox.map((i) => (
            <tr key={i.eventId}>
              <td>
                <div className="cell-stack">
                  <span className="mono small">{i.eventType}</span>
                  <span className="sub mono">{i.eventId}</span>
                </div>
              </td>
              <td className="small">{fmtDateTime(i.firstProcessedAt)}</td>
              <td className="hide-sm small muted">{fmtDateTime(i.lastSeenAt)}</td>
              <td className="r num" style={i.duplicateCount > 0 ? { fontWeight: 600 } : undefined}>
                {i.duplicateCount}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function DeadLetters({ data }: { data: ConsumerView }) {
  if (data.deadLetters.length === 0)
    return <Empty title="Dead-letter queue is empty">Messages the consumer cannot process after bounded retries land here with the error and an excerpt.</Empty>;
  return (
    <div className="table-wrap">
      <table className="data">
        <caption className="visually-hidden">Consumer dead letters</caption>
        <thead>
          <tr>
            <th scope="col">Message</th>
            <th scope="col">Error</th>
            <th scope="col" className="hide-sm">
              Position
            </th>
            <th scope="col">Received</th>
          </tr>
        </thead>
        <tbody>
          {data.deadLetters.map((d) => (
            <tr key={d.id}>
              <td>
                <span className="mono small">{d.eventId ? shortId(d.eventId) : "no event id"}</span>
                {d.payloadExcerpt && (
                  <div className="xs muted mono truncate" title={d.payloadExcerpt}>
                    {d.payloadExcerpt}
                  </div>
                )}
              </td>
              <td className="wrap small" style={{ color: "var(--bad-ink)" }}>
                {d.error}
              </td>
              <td className="hide-sm mono xs">
                {d.topic}[{d.partition}]@{d.offset}
              </td>
              <td className="small muted">{fmtDateTime(d.createdAt)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function Receipts({ data }: { data: ConsumerView }) {
  const ws = useWorkspace();
  const scaleOf = useScale();
  if (data.receipts.length === 0) return <Empty title="No receipts yet">The consumer writes one debit or credit advice per posted line.</Empty>;
  return (
    <div className="table-wrap">
      <table className="data">
        <caption className="visually-hidden">Receipts written by the consumer, most recent first</caption>
        <thead>
          <tr>
            <th scope="col">Advice</th>
            <th scope="col">Account</th>
            <th scope="col" className="r">
              Amount
            </th>
            <th scope="col" className="hide-sm">
              Written
            </th>
          </tr>
        </thead>
        <tbody>
          {data.receipts.map((r) => (
            <tr key={r.id}>
              <td>
                <div className="cell-stack">
                  <span>{r.kind === "DEBIT_ADVICE" ? "Debit advice" : "Credit advice"}</span>
                  <Link to={`${ws.base}/transfers/${r.transferId}`} className="sub">
                    transfer
                  </Link>
                </div>
              </td>
              <td className="mono small">{r.accountCode}</td>
              <td className="r">
                <Money minor={r.amountMinor} scale={scaleOf(r.currency)} currency={r.currency} />
              </td>
              <td className="hide-sm small muted">{fmtDateTime(r.createdAt)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
