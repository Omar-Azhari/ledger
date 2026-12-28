import { BrowserRouter, Navigate, Route, Routes, useLocation } from "react-router";
import { SessionWatcher, useSession } from "./session";
import { SandboxBanner, WorkspaceShell } from "./Shell";
import { ToastProvider } from "../ui/Toast";
import { SignIn } from "../pages/SignIn";
import { OverviewPage } from "../pages/Overview";
import { AccountsPage } from "../pages/Accounts";
import { AccountDetailPage } from "../pages/AccountDetail";
import { TransfersPage } from "../pages/Transfers";
import { TransferDetailPage } from "../pages/TransferDetail";
import { JournalPage } from "../pages/Journal";
import { RiskPage } from "../pages/Risk";
import { ReconciliationPage } from "../pages/Reconciliation";
import { ImportDetailPage } from "../pages/ImportDetail";
import { EventsPage } from "../pages/Events";
import { SettingsPage } from "../pages/Settings";
import { Callout } from "../ui/primitives";
import type { SessionView } from "../api/types";

export function App() {
  return (
    <BrowserRouter>
      <ToastProvider>
        <a className="skip-link" href="#main">
          Skip to content
        </a>
        <SandboxBanner />
        <SessionWatcher />
        <Root />
      </ToastProvider>
    </BrowserRouter>
  );
}

function Root() {
  const session = useSession();
  const location = useLocation();

  if (session.isLoading) {
    return (
      <div className="page" role="status" aria-live="polite">
        <span className="muted">Loading Ledger…</span>
      </div>
    );
  }
  if (session.isError) {
    return (
      <div className="page" style={{ maxWidth: 640 }}>
        <Callout tone="bad" title="The Ledger API is not reachable">
          {session.error.message} Start the API (see the README) and reload this page.
        </Callout>
      </div>
    );
  }
  const data = session.data ?? null;
  if (!data) {
    return (
      <Routes>
        <Route path="/sign-in" element={<SignIn />} />
        <Route path="*" element={<Navigate to="/sign-in" replace state={{ from: location.pathname + location.search }} />} />
      </Routes>
    );
  }
  return <SignedIn session={data} />;
}

function SignedIn({ session }: { session: SessionView }) {
  const first = session.memberships[0];
  const home = first ? `/w/${first.slug}/overview` : "/w/none/overview";
  return (
    <Routes>
      <Route path="/sign-in" element={<Navigate to={home} replace />} />
      <Route path="/w/:slug" element={<WorkspaceShell session={session} />}>
        <Route index element={<Navigate to="overview" replace />} />
        <Route path="overview" element={<OverviewPage />} />
        <Route path="accounts" element={<AccountsPage />} />
        <Route path="accounts/:accountId" element={<AccountDetailPage />} />
        <Route path="transfers" element={<TransfersPage />} />
        <Route path="transfers/:transferId" element={<TransferDetailPage />} />
        <Route path="journal" element={<JournalPage />} />
        <Route path="risk" element={<RiskPage />} />
        <Route path="reconciliation" element={<ReconciliationPage />} />
        <Route path="reconciliation/:importId" element={<ImportDetailPage />} />
        <Route path="events" element={<EventsPage />} />
        <Route path="settings" element={<SettingsPage />} />
        <Route path="*" element={<NotFound />} />
      </Route>
      <Route path="*" element={<Navigate to={home} replace />} />
    </Routes>
  );
}

function NotFound() {
  return (
    <div className="page">
      <h1>Page not found</h1>
      <p className="secondary" style={{ marginTop: 8 }}>
        This address does not match a Ledger screen. Use the navigation to continue.
      </p>
    </div>
  );
}
