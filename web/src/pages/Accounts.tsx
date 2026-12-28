import { useEffect, useMemo, useState } from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Search } from "lucide-react";
import { api, qs } from "../api/client";
import type { Account, WorkspaceSettings } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtRelative } from "../lib/format";
import { useDebounced } from "../lib/hooks";
import { sumMinor } from "../lib/money";
import { Dialog } from "../ui/Dialog";
import { Empty, Field, Money, PageHeader, RefId, SkeletonRows, describedBy } from "../ui/primitives";
import { AccountStatus } from "../ui/status";
import { ProblemCallout, fieldErrors } from "../ui/errors";
import { useToast } from "../ui/Toast";

export function AccountsPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const [search, setSearch] = useState(params.get("q") ?? "");
  const q = useDebounced(search.trim(), 300);
  const status = params.get("status") ?? "";
  const currency = params.get("currency") ?? "";
  const type = params.get("type") ?? "CUSTOMER";
  const [creating, setCreating] = useState(false);

  useEffect(() => {
    if ((params.get("q") ?? "") !== q) set("q", q);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [q]);

  const set = (k: string, v: string) => {
    const next = new URLSearchParams(params);
    if (v) next.set(k, v);
    else next.delete(k);
    setParams(next, { replace: true });
  };

  const accounts = useQuery({
    queryKey: ["accounts", ws.workspaceId, q, status, currency, type],
    queryFn: () => api<Account[]>(path(`/accounts${qs({ q, status, currency, type: type === "ALL" ? "" : type })}`)),
    placeholderData: (prev) => prev,
  });

  const currencies = useMemo(() => {
    const set = new Set((accounts.data ?? []).map((a) => a.currency));
    return [...set].sort();
  }, [accounts.data]);

  const totals = useMemo(() => {
    const byCcy = new Map<string, { scale: number; posted: bigint; held: bigint; available: bigint; n: number }>();
    for (const a of accounts.data ?? []) {
      if (a.type !== "CUSTOMER") continue;
      const t = byCcy.get(a.currency) ?? { scale: a.scale, posted: 0n, held: 0n, available: 0n, n: 0 };
      t.posted += sumMinor([a.postedMinor]);
      t.held += sumMinor([a.heldMinor]);
      t.available += sumMinor([a.availableMinor]);
      t.n += 1;
      byCcy.set(a.currency, t);
    }
    return [...byCcy.entries()].sort(([a], [b]) => (a === ws.baseCurrency ? -1 : b === ws.baseCurrency ? 1 : a.localeCompare(b)));
  }, [accounts.data, ws.baseCurrency]);

  return (
    <div className="page">
      <PageHeader
        title="Accounts"
        lede="Customer accounts hold simulated balances. Each currency has one funding clearing account that is the source of every opening balance."
        actions={
          ws.can("ADMIN") ? (
            <button type="button" className="btn primary" onClick={() => setCreating(true)}>
              <Plus size={16} aria-hidden="true" /> New account
            </button>
          ) : (
            <span className="small muted">Creating and funding accounts requires the admin role.</span>
          )
        }
      />

      {totals.length > 0 && (
        <div className="row" style={{ gap: 12, marginBottom: 16 }} aria-label="Customer balances by currency">
          {totals.map(([ccy, t]) => (
            <div key={ccy} className="panel" style={{ padding: "10px 14px", minWidth: 200 }}>
              <div className="xs muted">
                {ccy} · {t.n} customer {t.n === 1 ? "account" : "accounts"}
              </div>
              <div style={{ fontSize: 17, fontWeight: 500 }}>
                <Money minor={t.posted} scale={t.scale} currency={ccy} />
              </div>
              <div className="xs muted">
                held <Money minor={t.held} scale={t.scale} showCurrency={false} /> · available{" "}
                <Money minor={t.available} scale={t.scale} showCurrency={false} />
              </div>
            </div>
          ))}
        </div>
      )}

      <section className="panel" aria-label="Account list">
        <div className="toolbar" role="search">
          <div className="grow input-affix">
            <span className="lead">
              <Search size={15} aria-hidden="true" />
            </span>
            <label htmlFor="acc-q" className="visually-hidden">
              Search accounts
            </label>
            <input
              id="acc-q"
              className="input"
              placeholder="Search accounts"
              title="Account name or code"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          <label htmlFor="acc-status" className="visually-hidden">
            Status
          </label>
          <select id="acc-status" className="select" style={{ width: 140 }} value={status} onChange={(e) => set("status", e.target.value)}>
            <option value="">All statuses</option>
            <option value="ACTIVE">Active</option>
            <option value="FROZEN">Frozen</option>
            <option value="CLOSED">Closed</option>
          </select>
          <label htmlFor="acc-ccy" className="visually-hidden">
            Currency
          </label>
          <select id="acc-ccy" className="select" style={{ width: 130 }} value={currency} onChange={(e) => set("currency", e.target.value)}>
            <option value="">All currencies</option>
            {currencies.map((c) => (
              <option key={c}>{c}</option>
            ))}
            {currency && !currencies.includes(currency) && <option>{currency}</option>}
          </select>
          <label htmlFor="acc-type" className="visually-hidden">
            Account type
          </label>
          <select id="acc-type" className="select" style={{ width: 170 }} value={type} onChange={(e) => set("type", e.target.value)}>
            <option value="CUSTOMER">Customer accounts</option>
            <option value="FUNDING">Funding clearing</option>
            <option value="ALL">All types</option>
          </select>
        </div>
        <div className="table-wrap">
          <table className="data">
            <caption className="visually-hidden">Accounts</caption>
            <thead>
              <tr>
                <th scope="col">Account</th>
                <th scope="col" className="hide-sm">
                  Code
                </th>
                <th scope="col">Status</th>
                <th scope="col" className="r">
                  Posted
                </th>
                <th scope="col" className="r hide-sm">
                  Held
                </th>
                <th scope="col" className="r">
                  Available
                </th>
                <th scope="col" className="hide-md">
                  Last activity
                </th>
              </tr>
            </thead>
            {accounts.isLoading ? (
              <SkeletonRows cols={7} />
            ) : (
              <tbody>
                {(accounts.data ?? []).map((a) => (
                  <tr key={a.id} className="clickable" onClick={() => navigate(`${ws.base}/accounts/${a.id}`)}>
                    <td>
                      <div className="cell-stack">
                        <Link className="row-link" to={`${ws.base}/accounts/${a.id}`} onClick={(e) => e.stopPropagation()}>
                          {a.name}
                        </Link>
                        <span className="sub">
                          {a.type === "FUNDING" ? "Funding clearing · debit-normal" : "Customer"} · {a.currency}
                        </span>
                      </div>
                    </td>
                    <td className="hide-sm">
                      <RefId value={a.code} />
                    </td>
                    <td>
                      <AccountStatus status={a.status} />
                    </td>
                    <td className="r">
                      <Money minor={a.postedMinor} scale={a.scale} currency={a.currency} />
                    </td>
                    <td className="r hide-sm">
                      <Money minor={a.heldMinor} scale={a.scale} showCurrency={false} />
                    </td>
                    <td className="r">
                      <Money minor={a.availableMinor} scale={a.scale} showCurrency={false} />
                    </td>
                    <td className="hide-md muted small">{fmtRelative(a.lastActivityAt)}</td>
                  </tr>
                ))}
              </tbody>
            )}
          </table>
          {accounts.data && accounts.data.length === 0 && (
            <Empty title="No accounts match">
              {q || status || currency ? "Change the filters to see more accounts." : "Create an account and fund it from the clearing account."}
            </Empty>
          )}
          {accounts.isError && <div className="panel-body"><ProblemCallout error={accounts.error} /></div>}
        </div>
        <div className="panel-foot">
          Balances are the ledger projection, checked against journal lines by the integrity monitor. Customer accounts are credit-normal liabilities.
        </div>
      </section>

      <CreateAccountDialog open={creating} onClose={() => setCreating(false)} />
    </div>
  );
}

function CreateAccountDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const toast = useToast();
  const navigate = useNavigate();
  const [name, setName] = useState("");
  const [currency, setCurrency] = useState(ws.baseCurrency);

  const settings = useQuery({
    queryKey: ["settings", ws.workspaceId],
    queryFn: () => api<WorkspaceSettings>(path("/settings")),
    enabled: open,
    staleTime: 300_000,
  });

  const create = useMutation({
    mutationFn: () => api<Account>(path("/accounts"), { method: "POST", body: { name: name.trim(), currency } }),
    onSuccess: (a) => {
      void qc.invalidateQueries({ queryKey: ["accounts", ws.workspaceId] });
      toast.show("ok", `Account ${a.code} created`, "Fund it from the clearing account to give it an opening balance.");
      onClose();
      setName("");
      navigate(`${ws.base}/accounts/${a.id}`);
    },
  });

  const errs = fieldErrors(create.error);
  const nameError = errs.name ?? null;

  return (
    <Dialog
      open={open}
      onClose={() => {
        create.reset();
        onClose();
      }}
      busy={create.isPending}
      title="New customer account"
      description="Opens with a zero balance. Funding is a separate, balanced journal from the clearing account."
      footer={
        <>
          <button type="button" className="btn" onClick={onClose} disabled={create.isPending}>
            Cancel
          </button>
          <button type="submit" form="create-account" className="btn primary" disabled={create.isPending}>
            {create.isPending ? "Creating…" : "Create account"}
          </button>
        </>
      }
    >
      <form
        id="create-account"
        className="stack"
        onSubmit={(e) => {
          e.preventDefault();
          create.mutate();
        }}
        noValidate
      >
        {create.error && !nameError ? <ProblemCallout error={create.error} /> : null}
        <Field id="acc-name" label="Account name" hint="A synthetic business name, up to 80 characters." error={nameError}>
          <input
            id="acc-name"
            className="input"
            value={name}
            maxLength={80}
            onChange={(e) => setName(e.target.value)}
            aria-invalid={!!nameError}
            aria-describedby={describedBy("acc-name", true, nameError)}
            autoFocus
            required
          />
        </Field>
        <Field id="acc-ccy-new" label="Currency" hint="Cannot be changed later. Transfers must use the account currency.">
          <select id="acc-ccy-new" className="select" value={currency} onChange={(e) => setCurrency(e.target.value)} aria-describedby="acc-ccy-new-hint">
            {(settings.data?.currencies ?? [{ code: ws.baseCurrency, name: ws.baseCurrency, scale: 2 }]).map((c) => (
              <option key={c.code} value={c.code}>
                {c.code} · {c.name}
              </option>
            ))}
          </select>
        </Field>
      </form>
    </Dialog>
  );
}
