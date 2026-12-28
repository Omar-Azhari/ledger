import { useState } from "react";
import { useSearchParams } from "react-router";
import { useQuery } from "@tanstack/react-query";
import { api, qs } from "../api/client";
import type { AuditEntry, Page } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { useSettings } from "../app/useCurrencies";
import { fmtDateTime } from "../lib/format";
import { formatMinor } from "../lib/money";
import { useDebounced } from "../lib/hooks";
import { Empty, Loading, PageHeader, Pager, SkeletonRows, Tabs } from "../ui/primitives";
import { RoleBadge } from "../ui/status";
import { ProblemCallout } from "../ui/errors";

type TabId = "workspace" | "members" | "audit";

export function SettingsPage() {
  const [params, setParams] = useSearchParams();
  const tab = (params.get("tab") as TabId | null) ?? "workspace";
  return (
    <div className="page">
      <PageHeader title="Settings" lede="Workspace configuration, members and the audit log. Limits are set by the deployment and shown here read-only." />
      <section className="panel">
        <Tabs
          label="Settings sections"
          value={tab}
          onChange={(id) => setParams(id === "workspace" ? {} : { tab: id }, { replace: true })}
          tabs={[
            { id: "workspace", label: "Workspace" },
            { id: "members", label: "Members and roles" },
            { id: "audit", label: "Audit log" },
          ]}
        />
        <div role="tabpanel" id={`panel-${tab}`} aria-labelledby={`tab-${tab}`}>
          {tab === "workspace" && <WorkspaceTab />}
          {tab === "members" && <MembersTab />}
          {tab === "audit" && <AuditTab />}
        </div>
      </section>
    </div>
  );
}

function WorkspaceTab() {
  const ws = useWorkspace();
  const settings = useSettings();
  if (settings.isError) return <div className="panel-body"><ProblemCallout error={settings.error} /></div>;
  const s = settings.data;
  if (!s) return <Loading />;
  const baseScale = s.currencies.find((c) => c.code === ws.baseCurrency)?.scale ?? 2;
  return (
    <div className="grid-2" style={{ gap: 0 }}>
      <div className="panel-body stack" style={{ borderRight: "1px solid var(--line)" }}>
        <h2>Workspace</h2>
        <dl className="kv">
          <dt>Name</dt>
          <dd>{s.name}</dd>
          <dt>Slug</dt>
          <dd className="mono small">{ws.slug}</dd>
          <dt>Workspace id</dt>
          <dd className="mono small">{s.id}</dd>
          <dt>Base currency</dt>
          <dd>{ws.baseCurrency}</dd>
          <dt>Your role</dt>
          <dd>
            <RoleBadge role={s.yourRole} />
          </dd>
          <dt>Environment</dt>
          <dd>
            Sandbox{s.demoMode ? " · demo mode (synthetic seed data, fault injection enabled)" : ""}
          </dd>
        </dl>
        <h3>Currencies</h3>
        <div className="row">
          {s.currencies.map((c) => (
            <span key={c.code} className="tag" title={c.name}>
              {c.code} · {c.scale} dp
            </span>
          ))}
        </div>
      </div>
      <div className="panel-body stack">
        <h2>Limits</h2>
        <dl className="kv">
          <dt>Largest transfer</dt>
          <dd className="num">
            {formatMinor(s.limits.maxTransferMinor, baseScale)} {ws.baseCurrency}
            <span className="xs muted" style={{ display: "block" }}>
              {Number(s.limits.maxTransferMinor).toLocaleString("en-US")} minor units in any currency
            </span>
          </dd>
          <dt>Reversal window</dt>
          <dd>{s.limits.reversalWindowDays} days after posting</dd>
          <dt>Statement file</dt>
          <dd>
            {(s.limits.maxStatementBytes / 1024 / 1024).toFixed(0)} MiB, {s.limits.maxStatementRows.toLocaleString("en-US")} rows
          </dd>
          <dt>Sign-in attempts</dt>
          <dd>{s.limits.loginAttemptsPerMinute} per minute per account</dd>
          <dt>Mutations</dt>
          <dd>{s.limits.mutationsPerMinute} per minute per user</dd>
        </dl>
        <p className="small muted">
          This is a sandbox. It holds synthetic accounts and simulated funds, connects to no bank or card network and makes no compliance claim.
        </p>
      </div>
    </div>
  );
}

const roleText: Record<string, string> = {
  VIEWER: "Reads every screen and exports.",
  OPERATOR: "Creates transfers, imports statements, resolves exceptions.",
  REVIEWER: "Decides risk cases (never their own) and reverses transfers.",
  ADMIN: "Creates, funds, freezes and closes accounts; edits rules; requeues events.",
};

function MembersTab() {
  const settings = useSettings();
  if (settings.isError) return <div className="panel-body"><ProblemCallout error={settings.error} /></div>;
  const s = settings.data;
  if (!s) return <Loading />;
  return (
    <>
      <div className="table-wrap">
        <table className="data">
          <caption className="visually-hidden">Workspace members</caption>
          <thead>
            <tr>
              <th scope="col">Member</th>
              <th scope="col">Role</th>
              <th scope="col" className="hide-sm">
                Can
              </th>
              <th scope="col" className="hide-md">
                Since
              </th>
            </tr>
          </thead>
          <tbody>
            {s.members.map((m) => (
              <tr key={m.userId}>
                <td>
                  <div className="cell-stack">
                    <span style={{ fontWeight: 500 }}>{m.displayName}</span>
                    <span className="sub mono">{m.email}</span>
                  </div>
                </td>
                <td>
                  <RoleBadge role={m.role} />
                </td>
                <td className="hide-sm small secondary wrap">{roleText[m.role]}</td>
                <td className="hide-md small muted">{fmtDateTime(m.since)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="panel-foot">
        Roles are cumulative: each includes the ones above it. Membership changes are made with the seed or by an administrator in the database; there is no
        self-service invite flow in this sandbox.
      </div>
    </>
  );
}

function AuditTab() {
  const ws = useWorkspace();
  const path = useWsPath();
  const [search, setSearch] = useState("");
  const action = useDebounced(search.trim(), 300);
  const [page, setPage] = useState(0);
  const audit = useQuery({
    queryKey: ["audit", ws.workspaceId, action, page],
    queryFn: () => api<Page<AuditEntry>>(path(`/audit${qs({ action, page, size: 30 })}`)),
    placeholderData: (prev) => prev,
  });
  return (
    <>
      <div className="toolbar">
        <label htmlFor="au-action" className="small secondary">
          Action
        </label>
        <input
          id="au-action"
          className="input mono"
          style={{ maxWidth: 260 }}
          placeholder="e.g. transfer.created"
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            setPage(0);
          }}
        />
        <span className="small muted" style={{ marginLeft: "auto" }}>
          Append-only. Secrets and passwords are never stored.
        </span>
      </div>
      <div className="table-wrap">
        <table className="data">
          <caption className="visually-hidden">Audit log, newest first</caption>
          <thead>
            <tr>
              <th scope="col">When</th>
              <th scope="col">Actor</th>
              <th scope="col">Action</th>
              <th scope="col" className="hide-md">
                Details
              </th>
            </tr>
          </thead>
          {audit.isLoading ? (
            <SkeletonRows cols={4} />
          ) : (
            <tbody>
              {(audit.data?.items ?? []).map((a) => (
                <tr key={a.id}>
                  <td className="small muted" style={{ whiteSpace: "nowrap" }}>
                    {fmtDateTime(a.createdAt)}
                  </td>
                  <td className="small">{a.actorLabel}</td>
                  <td>
                    <div className="cell-stack">
                      <span className="mono small">{a.action}</span>
                      <span className="sub">
                        {a.targetType}
                        {a.targetId ? ` · ${a.targetId.slice(0, 8)}` : ""}
                      </span>
                    </div>
                  </td>
                  <td className="hide-md wrap">
                    {a.details && Object.keys(a.details).length > 0 ? (
                      <dl className="audit-details">
                        {Object.entries(a.details).map(([k, v]) => (
                          <div key={k}>
                            <dt>{k}</dt>
                            <dd>{typeof v === "string" ? v : JSON.stringify(v)}</dd>
                          </div>
                        ))}
                      </dl>
                    ) : (
                      <span className="muted">—</span>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          )}
        </table>
        {audit.data && audit.data.total === 0 && <Empty title="No audit entries match">Clear the action filter to see all entries.</Empty>}
        {audit.isError && (
          <div className="panel-body">
            <ProblemCallout error={audit.error} />
          </div>
        )}
      </div>
      {audit.data && audit.data.total > audit.data.size && <Pager page={audit.data.page} size={audit.data.size} total={audit.data.total} onPage={setPage} />}
    </>
  );
}
