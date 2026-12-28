import { useState, type ReactNode } from "react";
import { AlertTriangle, Check, CircleAlert, Copy, Info, CheckCircle2 } from "lucide-react";
import { formatMinor, toBigInt } from "../lib/money";

export type Tone = "ok" | "warn" | "bad" | "info" | "rev" | "muted";

export function Badge({ tone = "muted", children, dot = false, title }: { tone?: Tone; children: ReactNode; dot?: boolean; title?: string }) {
  return (
    <span className={`badge ${tone === "muted" ? "" : tone}`} title={title}>
      {dot && <span className="dot" aria-hidden="true" />}
      {children}
    </span>
  );
}

export function Money({
  minor,
  scale,
  currency,
  sign,
  showCurrency = true,
  className = "",
}: {
  minor: string | bigint | null | undefined;
  scale: number;
  currency?: string;
  sign?: "auto" | "always" | "never";
  showCurrency?: boolean;
  className?: string;
}) {
  if (minor === null || minor === undefined) return <span className="muted">—</span>;
  const value = toBigInt(minor);
  const cls = ["money", value < 0n ? "neg" : "", value === 0n ? "zero" : "", className].filter(Boolean).join(" ");
  return (
    <span className={cls}>
      {formatMinor(value, scale, { sign })}
      {showCurrency && currency && <span className="ccy">{currency}</span>}
    </span>
  );
}

export function CopyButton({ value, label }: { value: string; label: string }) {
  const [copied, setCopied] = useState(false);
  return (
    <button
      type="button"
      className="copy-btn"
      aria-label={copied ? "Copied" : `Copy ${label}`}
      title={copied ? "Copied" : `Copy ${label}`}
      onClick={(e) => {
        e.stopPropagation();
        e.preventDefault();
        void navigator.clipboard?.writeText(value).then(() => {
          setCopied(true);
          window.setTimeout(() => setCopied(false), 1400);
        });
      }}
    >
      {copied ? <Check size={13} aria-hidden="true" /> : <Copy size={13} aria-hidden="true" />}
    </button>
  );
}

/** A reference id in mono, with an optional copy affordance. */
export function RefId({ value, copy = false, label = "reference" }: { value: string | null | undefined; copy?: boolean; label?: string }) {
  if (!value) return <span className="muted">—</span>;
  return (
    <span className="ref">
      {value}
      {copy && <CopyButton value={value} label={label} />}
    </span>
  );
}

export function Field({
  id,
  label,
  hint,
  error,
  children,
  optional,
}: {
  id: string;
  label: string;
  hint?: ReactNode;
  error?: string | null;
  children: ReactNode;
  optional?: boolean;
}) {
  return (
    <div className="field">
      <label htmlFor={id}>
        {label}
        {optional && <span className="muted" style={{ fontWeight: 400 }}> (optional)</span>}
      </label>
      {children}
      {hint && !error && (
        <div className="hint" id={`${id}-hint`}>
          {hint}
        </div>
      )}
      {error && (
        <div className="error" id={`${id}-error`} role="alert">
          <CircleAlert size={14} aria-hidden="true" style={{ marginTop: 2, flex: "none" }} />
          <span>{error}</span>
        </div>
      )}
    </div>
  );
}

export function describedBy(id: string, hint: unknown, error: unknown): string | undefined {
  if (error) return `${id}-error`;
  if (hint) return `${id}-hint`;
  return undefined;
}

export function Callout({ tone = "info", title, children, action }: { tone?: "info" | "warn" | "bad" | "ok"; title?: ReactNode; children?: ReactNode; action?: ReactNode }) {
  const Icon = tone === "ok" ? CheckCircle2 : tone === "info" ? Info : tone === "warn" ? AlertTriangle : CircleAlert;
  return (
    <div className={`callout ${tone === "info" ? "" : tone}`} role={tone === "bad" ? "alert" : undefined}>
      <Icon size={16} aria-hidden="true" />
      <div style={{ flex: 1, minWidth: 0 }}>
        {title && <div className="title">{title}</div>}
        {children && <div className={title ? "small secondary" : ""} style={title ? { marginTop: 2 } : undefined}>{children}</div>}
      </div>
      {action}
    </div>
  );
}

export function Empty({ title, children, actions }: { title: string; children?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="empty">
      <div className="title">{title}</div>
      {children && <p>{children}</p>}
      {actions && <div className="actions">{actions}</div>}
    </div>
  );
}

export function SkeletonRows({ rows = 6, cols = 5 }: { rows?: number; cols?: number }) {
  return (
    <tbody aria-hidden="true">
      {Array.from({ length: rows }, (_, r) => (
        <tr key={r}>
          {Array.from({ length: cols }, (_, c) => (
            <td key={c}>
              <span className="skeleton" style={{ width: `${40 + ((r * 7 + c * 13) % 45)}%` }} />
            </td>
          ))}
        </tr>
      ))}
    </tbody>
  );
}

export function Loading({ label = "Loading" }: { label?: string }) {
  return (
    <div className="panel-body stack-sm" role="status" aria-live="polite">
      <span className="visually-hidden">{label}…</span>
      <span className="skeleton" style={{ width: "40%" }} />
      <span className="skeleton" style={{ width: "70%" }} />
      <span className="skeleton" style={{ width: "55%" }} />
    </div>
  );
}

export function Pager({ page, size, total, onPage }: { page: number; size: number; total: number; onPage: (p: number) => void }) {
  const pages = Math.max(1, Math.ceil(total / size));
  const from = total === 0 ? 0 : page * size + 1;
  const to = Math.min(total, (page + 1) * size);
  return (
    <nav className="pager" aria-label="Pagination">
      <span>
        {from.toLocaleString("en-US")}–{to.toLocaleString("en-US")} of {total.toLocaleString("en-US")}
      </span>
      <span className="row">
        <button type="button" className="btn sm" disabled={page <= 0} onClick={() => onPage(page - 1)}>
          Previous
        </button>
        <span className="hide-sm">
          Page {page + 1} of {pages}
        </span>
        <button type="button" className="btn sm" disabled={page + 1 >= pages} onClick={() => onPage(page + 1)}>
          Next
        </button>
      </span>
    </nav>
  );
}

export function Tabs<T extends string>({
  tabs,
  value,
  onChange,
  label,
}: {
  tabs: { id: T; label: string; count?: number | null }[];
  value: T;
  onChange: (id: T) => void;
  label: string;
}) {
  return (
    <div
      className="tabs"
      role="tablist"
      aria-label={label}
      onKeyDown={(e) => {
        const idx = tabs.findIndex((t) => t.id === value);
        if (e.key === "ArrowRight" || e.key === "ArrowLeft") {
          e.preventDefault();
          const next = tabs[(idx + (e.key === "ArrowRight" ? 1 : tabs.length - 1)) % tabs.length];
          if (next) {
            onChange(next.id);
            requestAnimationFrame(() => document.getElementById(`tab-${next.id}`)?.focus());
          }
        }
      }}
    >
      {tabs.map((t) => (
        <button
          key={t.id}
          id={`tab-${t.id}`}
          type="button"
          role="tab"
          aria-selected={t.id === value}
          aria-controls={`panel-${t.id}`}
          tabIndex={t.id === value ? 0 : -1}
          onClick={() => onChange(t.id)}
        >
          {t.label}
          {t.count !== undefined && t.count !== null && <span className="count">{t.count.toLocaleString("en-US")}</span>}
        </button>
      ))}
    </div>
  );
}

export function Segmented<T extends string>({
  options,
  value,
  onChange,
  label,
}: {
  options: { id: T; label: string }[];
  value: T;
  onChange: (id: T) => void;
  label: string;
}) {
  return (
    <div className="segmented" role="group" aria-label={label}>
      {options.map((o) => (
        <button key={o.id} type="button" aria-pressed={o.id === value} onClick={() => onChange(o.id)}>
          {o.label}
        </button>
      ))}
    </div>
  );
}

export function PageHeader({ title, eyebrow, lede, actions }: { title: ReactNode; eyebrow?: ReactNode; lede?: ReactNode; actions?: ReactNode }) {
  return (
    <header className="page-header">
      <div style={{ minWidth: 0 }}>
        {eyebrow && <div className="eyebrow">{eyebrow}</div>}
        <h1>{title}</h1>
        {lede && <p className="lede">{lede}</p>}
      </div>
      {actions && <div className="page-actions">{actions}</div>}
    </header>
  );
}
