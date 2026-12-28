import { useEffect, useState, type ReactNode } from "react";
import { NavLink, Outlet, useLocation, useNavigate, useParams, Navigate } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ArrowLeftRight,
  BookOpenText,
  FileCheck2,
  LayoutDashboard,
  LogOut,
  Menu,
  RadioTower,
  Settings,
  ShieldAlert,
  WalletCards,
} from "lucide-react";
import { api } from "../api/client";
import type { EventsSummary, Overview, SessionView } from "../api/types";
import { atLeast, sessionKey, WorkspaceProvider, type WorkspaceCtx } from "./session";
import { Logo } from "./Logo";

const nav = [
  { to: "overview", label: "Overview", icon: LayoutDashboard },
  { to: "accounts", label: "Accounts", icon: WalletCards },
  { to: "transfers", label: "Transfers", icon: ArrowLeftRight },
  { to: "journal", label: "Journal", icon: BookOpenText },
  { to: "risk", label: "Risk review", icon: ShieldAlert, count: "risk" as const },
  { to: "reconciliation", label: "Reconciliation", icon: FileCheck2, count: "recon" as const },
  { to: "events", label: "Events", icon: RadioTower, count: "events" as const },
  { to: "settings", label: "Settings", icon: Settings },
];

function initials(name: string) {
  return name
    .split(/\s+/)
    .slice(0, 2)
    .map((p) => p.charAt(0).toUpperCase())
    .join("");
}

export function SandboxBanner() {
  return (
    <div className="sandbox-banner" role="note">
      <strong>Sandbox</strong>
      <span className="sep" aria-hidden="true">
        ·
      </span>
      <span className="hide-sm">Synthetic accounts and simulated funds</span>
      <span className="sep hide-sm" aria-hidden="true">
        ·
      </span>
      <span>No real money moves</span>
    </div>
  );
}

export function WorkspaceShell({ session }: { session: SessionView }) {
  const { slug } = useParams();
  const membership = session.memberships.find((m) => m.slug === slug);
  if (!membership) {
    const first = session.memberships[0];
    return first ? <Navigate to={`/w/${first.slug}/overview`} replace /> : <NoWorkspace />;
  }
  const ctx: WorkspaceCtx = {
    ...membership,
    user: session.user,
    demoMode: session.demoMode,
    can: (r) => atLeast(membership.role, r),
    base: `/w/${membership.slug}`,
  };
  return (
    <WorkspaceProvider value={ctx}>
      <Frame ctx={ctx} session={session}>
        <Outlet />
      </Frame>
    </WorkspaceProvider>
  );
}

function NoWorkspace() {
  return (
    <main className="page" id="main">
      <h1>No workspace</h1>
      <p className="secondary" style={{ marginTop: 8 }}>
        Your account is not a member of any sandbox workspace. Ask a workspace admin to add you.
      </p>
    </main>
  );
}

function Frame({ ctx, session, children }: { ctx: WorkspaceCtx; session: SessionView; children: ReactNode }) {
  const [open, setOpen] = useState(false);
  const location = useLocation();
  const navigate = useNavigate();
  const qc = useQueryClient();

  useEffect(() => setOpen(false), [location.pathname]);

  const health = useQuery({
    queryKey: ["nav-health", ctx.workspaceId],
    queryFn: () => api<Overview>(`/api/workspaces/${ctx.workspaceId}/overview`),
    refetchInterval: 30_000,
    select: (o) => o.health,
  });
  const events = useQuery({
    queryKey: ["events-summary", ctx.workspaceId],
    queryFn: () => api<EventsSummary>(`/api/workspaces/${ctx.workspaceId}/events/summary`),
    refetchInterval: 15_000,
  });

  const counts = {
    risk: health.data?.pendingReview ?? 0,
    recon: health.data?.reconciliationExceptions ?? 0,
    events: (health.data?.outboxDead ?? 0) + (health.data?.consumerDeadLetters ?? 0),
  };

  const current = nav.find((n) => location.pathname.startsWith(`${ctx.base}/${n.to}`));

  async function signOut() {
    try {
      await api("/api/auth/logout", { method: "POST" });
    } finally {
      qc.clear();
      qc.setQueryData(sessionKey, null);
      navigate("/sign-in", { replace: true });
    }
  }

  const broker = events.data?.broker;
  const relay = events.data?.components.find((c) => c.component === "outbox-relay");
  const pipelineOk = broker?.reachable && (relay?.healthy ?? true);

  return (
    <div className="shell">
      {open && <div className="scrim" onClick={() => setOpen(false)} aria-hidden="true" />}
      <aside className={`sidebar ${open ? "open" : ""}`} aria-label="Workspace navigation">
        <a className="brand" href={`${ctx.base}/overview`} onClick={(e) => { e.preventDefault(); navigate(`${ctx.base}/overview`); }}>
          <Logo size={24} />
          Ledger
        </a>
        <div className="workspace-switch">
          <label htmlFor="ws-switch" className="visually-hidden">
            Workspace
          </label>
          <select
            id="ws-switch"
            value={ctx.slug}
            onChange={(e) => navigate(`/w/${e.target.value}/overview`)}
          >
            {session.memberships.map((m) => (
              <option key={m.slug} value={m.slug}>
                {m.name}
              </option>
            ))}
          </select>
        </div>
        <div className="workspace-role">
          Signed in as <strong>{ctx.role.charAt(0) + ctx.role.slice(1).toLowerCase()}</strong> · base {ctx.baseCurrency}
        </div>
        <nav className="nav" aria-label="Primary">
          {nav.map((n) => {
            const Icon = n.icon;
            const count = n.count ? counts[n.count] : 0;
            return (
              <NavLink key={n.to} to={`${ctx.base}/${n.to}`}>
                <Icon size={17} aria-hidden="true" />
                <span>{n.label}</span>
                {count > 0 && (
                  <span className={`nav-count ${n.count === "events" ? "bad" : ""}`} aria-label={`${count} need attention`}>
                    {count}
                  </span>
                )}
              </NavLink>
            );
          })}
        </nav>
        <div className="sidebar-foot">
          <a className="system-line" href={`${ctx.base}/events`} onClick={(e) => { e.preventDefault(); navigate(`${ctx.base}/events`); }} style={{ textDecoration: "none" }}>
            <span
              aria-hidden="true"
              style={{
                width: 8,
                height: 8,
                borderRadius: "50%",
                background: events.isLoading ? "var(--line-strong)" : pipelineOk ? "var(--ok-ink)" : "var(--bad-ink)",
              }}
            />
            <span>
              {events.isLoading
                ? "Checking event pipeline…"
                : pipelineOk
                  ? `Event pipeline healthy · lag ${broker?.totalLag ?? 0}`
                  : broker && !broker.reachable
                    ? "Broker unreachable · events queued"
                    : "Event pipeline degraded"}
            </span>
          </a>
          <div className="user-line">
            <span className="avatar" aria-hidden="true">
              {initials(session.user.displayName)}
            </span>
            <div className="who">
              <div style={{ fontWeight: 500 }}>{session.user.displayName}</div>
              <div className="xs muted">{session.user.email}</div>
            </div>
            <button type="button" className="btn ghost icon sm" onClick={signOut} aria-label="Sign out" title="Sign out">
              <LogOut size={16} aria-hidden="true" />
            </button>
          </div>
        </div>
      </aside>
      <div className="main">
        <div className="mobile-bar">
          <button type="button" className="btn ghost icon" onClick={() => setOpen(true)} aria-label="Open navigation" aria-expanded={open}>
            <Menu size={18} aria-hidden="true" />
          </button>
          <span className="title">{current?.label ?? "Ledger"}</span>
          <span className="xs muted">{ctx.name}</span>
        </div>
        <main id="main" tabIndex={-1} style={{ outline: "none" }}>
          {children}
        </main>
      </div>
    </div>
  );
}
