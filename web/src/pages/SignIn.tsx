import { useState, type FormEvent } from "react";
import { useNavigate, useLocation } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { BookOpenText, FileCheck2, RadioTower, ShieldCheck } from "lucide-react";
import { api, ApiError } from "../api/client";
import type { DemoInfo, SessionView } from "../api/types";
import { sessionKey } from "../app/session";
import { Logo } from "../app/Logo";
import { Callout, Field, describedBy } from "../ui/primitives";

export function SignIn() {
  const qc = useQueryClient();
  const navigate = useNavigate();
  const location = useLocation();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const demo = useQuery({
    queryKey: ["demo-directory"],
    queryFn: () => api<DemoInfo>("/api/auth/demo"),
    staleTime: Infinity,
    retry: false,
  });

  async function submit(e: FormEvent) {
    e.preventDefault();
    setError(null);
    if (!email.trim() || !password) {
      setError("Enter your e-mail and password.");
      return;
    }
    setBusy(true);
    try {
      const session = await api<SessionView>("/api/auth/login", { method: "POST", body: { email: email.trim(), password } });
      qc.clear();
      qc.setQueryData(sessionKey, session);
      const from = (location.state as { from?: string } | null)?.from;
      const first = session.memberships[0];
      navigate(from && from.startsWith("/w/") ? from : first ? `/w/${first.slug}/overview` : "/", { replace: true });
    } catch (err) {
      if (err instanceof ApiError) {
        setError(err.code === "RATE_LIMITED" ? err.message : err.status === 401 ? "E-mail or password is incorrect." : err.message);
      } else {
        setError("Sign-in failed. Try again.");
      }
    } finally {
      setBusy(false);
    }
  }

  const users = demo.data?.demoMode ? demo.data.users : [];

  return (
    <div className="signin">
      <section className="signin-aside" aria-labelledby="product-name">
        <div className="row" style={{ gap: 10 }}>
          <Logo size={28} />
          <span id="product-name" style={{ fontWeight: 600, fontSize: 18 }}>
            Ledger
          </span>
        </div>
        <div className="stack-sm">
          <h1 style={{ fontSize: 26, maxWidth: "22ch" }}>Transaction engine and reconciliation workbench</h1>
          <p className="statement">
            A double-entry sandbox for posting transfers, reviewing risk, tracing events and matching statements. Every
            account is synthetic and every amount is simulated.
          </p>
        </div>
        <ul>
          <li>
            <BookOpenText size={16} aria-hidden="true" />
            <span>Balanced journals enforced by the database, with idempotent posting and compensating reversals.</span>
          </li>
          <li>
            <ShieldCheck size={16} aria-hidden="true" />
            <span>Risk rules run before posting. Held funds are real reservations until a reviewer decides.</span>
          </li>
          <li>
            <RadioTower size={16} aria-hidden="true" />
            <span>Transactional outbox to Kafka, a deduplicating consumer and a visible dead-letter queue.</span>
          </li>
          <li>
            <FileCheck2 size={16} aria-hidden="true" />
            <span>Statement imports never alter the ledger. Ambiguous lines stay exceptions until matched with a reason.</span>
          </li>
        </ul>
      </section>
      <section className="signin-form">
        <div className="signin-card stack">
          <div>
            <h2 style={{ fontSize: 20 }}>Sign in</h2>
            <p className="secondary small" style={{ marginTop: 4 }}>
              Use a sandbox account for this deployment.
            </p>
          </div>
          {error && <Callout tone="bad">{error}</Callout>}
          <form className="stack" onSubmit={submit} noValidate>
            <Field id="email" label="E-mail">
              <input
                id="email"
                className="input"
                type="email"
                autoComplete="username"
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                aria-describedby={describedBy("email", null, null)}
                required
              />
            </Field>
            <Field
              id="password"
              label="Password"
              hint={users.length > 0 ? "Demo password: set by LEDGER_DEMO_PASSWORD (the default is in the README)." : undefined}
            >
              <input
                id="password"
                className="input"
                type="password"
                autoComplete="current-password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                aria-describedby={describedBy("password", users.length > 0, null)}
                required
              />
            </Field>
            <button className="btn primary" type="submit" disabled={busy} style={{ minHeight: 40 }}>
              {busy ? "Signing in…" : "Sign in"}
            </button>
          </form>
          {users.length > 0 && (
            <div className="stack-sm">
              <div className="small" style={{ fontWeight: 500 }}>
                Sandbox users
              </div>
              <p className="small muted">Choose one to fill in the e-mail. Roles differ per workspace.</p>
              <ul className="demo-users">
                {users.map((u) => (
                  <li key={u.email}>
                    <button
                      type="button"
                      onClick={() => {
                        setEmail(u.email);
                        document.getElementById("password")?.focus();
                      }}
                    >
                      <span className="avatar" aria-hidden="true">
                        {u.displayName
                          .split(" ")
                          .map((p) => p.charAt(0))
                          .join("")
                          .slice(0, 2)}
                      </span>
                      <span style={{ minWidth: 0 }}>
                        <span style={{ display: "block", fontWeight: 500 }}>{u.displayName}</span>
                        <span className="roles" style={{ display: "block" }}>
                          <span className="mono">{u.email}</span> · {u.roles.replace(/\b(ADMIN|REVIEWER|OPERATOR|VIEWER)\b/g, (r) => r.charAt(0) + r.slice(1).toLowerCase())}
                        </span>
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            </div>
          )}
        </div>
      </section>
    </div>
  );
}
