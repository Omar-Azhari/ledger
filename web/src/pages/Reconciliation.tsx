import { useRef, useState } from "react";
import { Link, useNavigate } from "react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Download, FileSpreadsheet, FileUp } from "lucide-react";
import { api } from "../api/client";
import type { ImportDetail, ImportSummary, Page, StatementFormat } from "../api/types";
import { useWorkspace, useWsPath } from "../app/session";
import { fmtDate, fmtDateTime } from "../lib/format";
import { Badge, Empty, Field, PageHeader, Pager, SkeletonRows } from "../ui/primitives";
import { ProblemCallout } from "../ui/errors";
import { useToast } from "../ui/Toast";

export function ReconciliationPage() {
  const ws = useWorkspace();
  const path = useWsPath();
  const navigate = useNavigate();
  const [page, setPage] = useState(0);

  const imports = useQuery({
    queryKey: ["recon-imports", ws.workspaceId, page],
    queryFn: () => api<Page<ImportSummary>>(path(`/reconciliation/imports?page=${page}&size=20`)),
    placeholderData: (prev) => prev,
  });

  return (
    <div className="page">
      <PageHeader
        title="Reconciliation"
        lede="Import a statement and compare it with posted transfers. The ledger is never changed to force a match: unclear lines stay exceptions until an operator matches or dismisses them with a reason."
        actions={
          <a className="btn" href={path("/reconciliation/sample.csv?days=14")} download>
            <Download size={15} aria-hidden="true" /> Sample statement
          </a>
        }
      />
      <div className="grid-main-side">
        <section className="panel" aria-labelledby="imp-h">
          <div className="panel-head">
            <h2 id="imp-h">Imports</h2>
            <span className="hint">Newest first</span>
          </div>
          <div className="table-wrap">
            <table className="data">
              <caption className="visually-hidden">Statement imports</caption>
              <thead>
                <tr>
                  <th scope="col">Statement</th>
                  <th scope="col" className="hide-sm">
                    Period
                  </th>
                  <th scope="col" className="r">
                    Lines
                  </th>
                  <th scope="col">Status</th>
                </tr>
              </thead>
              {imports.isLoading ? (
                <SkeletonRows cols={4} rows={4} />
              ) : (
                <tbody>
                  {(imports.data?.items ?? []).map((i) => (
                    <tr key={i.id} className="clickable" onClick={() => navigate(`${ws.base}/reconciliation/${i.id}`)}>
                      <td>
                        <div className="cell-stack">
                          <Link to={`${ws.base}/reconciliation/${i.id}`} className="row-link" onClick={(e) => e.stopPropagation()}>
                            {i.fileName}
                          </Link>
                          <span className="sub">
                            {i.sourceLabel} · {i.importedByName}, {fmtDateTime(i.createdAt)}
                          </span>
                        </div>
                      </td>
                      <td className="hide-sm small">
                        {i.periodStart ? `${fmtDate(i.periodStart)} – ${fmtDate(i.periodEnd)}` : <span className="muted">—</span>}
                      </td>
                      <td className="r small">
                        <span className="num">{i.rowCount}</span>
                        <div className="xs muted">
                          {i.matched} matched{i.dismissed ? ` · ${i.dismissed} dismissed` : ""}
                          {i.errorCount ? ` · ${i.errorCount} rejected` : ""}
                        </div>
                      </td>
                      <td>
                        {i.exceptions > 0 ? (
                          <Badge tone="warn" dot>
                            {i.exceptions} open
                          </Badge>
                        ) : (
                          <Badge tone="ok" dot>
                            Reconciled
                          </Badge>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              )}
            </table>
            {imports.data && imports.data.total === 0 && (
              <Empty title="No statements imported">Upload a statement CSV or import the generated sample to see matching and exceptions.</Empty>
            )}
            {imports.isError && (
              <div className="panel-body">
                <ProblemCallout error={imports.error} />
              </div>
            )}
          </div>
          {imports.data && imports.data.total > imports.data.size && (
            <Pager page={imports.data.page} size={imports.data.size} total={imports.data.total} onPage={setPage} />
          )}
        </section>
        {ws.can("OPERATOR") ? (
          <UploadPanel />
        ) : (
          <section className="panel">
            <div className="panel-body small secondary">Importing statements requires the operator role. You can view imports and their exceptions.</div>
          </section>
        )}
      </div>
    </div>
  );
}

function UploadPanel() {
  const ws = useWorkspace();
  const path = useWsPath();
  const qc = useQueryClient();
  const navigate = useNavigate();
  const toast = useToast();
  const input = useRef<HTMLInputElement>(null);
  const [file, setFile] = useState<File | null>(null);
  const [format, setFormat] = useState("ledger-clearing-v1");
  const [sourceLabel, setSourceLabel] = useState("");
  const [over, setOver] = useState(false);

  const formats = useQuery({
    queryKey: ["recon-formats", ws.workspaceId],
    queryFn: () => api<StatementFormat[]>(path("/reconciliation/formats")),
    staleTime: Infinity,
  });
  const selected = formats.data?.find((f) => f.id === format);

  const done = (d: ImportDetail) => {
    void qc.invalidateQueries({ queryKey: ["recon-imports", ws.workspaceId] });
    void qc.invalidateQueries({ queryKey: ["nav-health", ws.workspaceId] });
    toast.show(
      "ok",
      `Imported ${d.summary.fileName}`,
      `${d.summary.matched} matched automatically, ${d.summary.exceptions} exception(s)${d.summary.errorCount ? `, ${d.summary.errorCount} row(s) rejected` : ""}.`,
    );
    navigate(`${ws.base}/reconciliation/${d.summary.id}`);
  };

  const upload = useMutation({
    mutationFn: () => {
      if (!file) throw new Error("Choose a CSV file first.");
      const form = new FormData();
      form.set("file", file);
      form.set("format", format);
      if (sourceLabel.trim()) form.set("sourceLabel", sourceLabel.trim());
      return api<ImportDetail>(path("/reconciliation/imports"), { method: "POST", form });
    },
    onSuccess: done,
  });
  const sample = useMutation({
    mutationFn: () => api<ImportDetail>(path("/reconciliation/imports/sample?days=14"), { method: "POST" }),
    onSuccess: done,
  });

  return (
    <section className="panel" aria-labelledby="up-h">
      <div className="panel-head">
        <h2 id="up-h">Import a statement</h2>
      </div>
      <form
        className="panel-body stack"
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          upload.mutate();
        }}
      >
        {upload.error && <ProblemCallout error={upload.error} title="Import rejected" />}
        <Field id="up-format" label="Format" hint={selected ? <span className="mono xs" style={{ overflowWrap: "anywhere" }}>{selected.header.join(", ")}</span> : undefined}>
          <select id="up-format" className="select" value={format} onChange={(e) => setFormat(e.target.value)} aria-describedby="up-format-hint">
            {(formats.data ?? []).map((f) => (
              <option key={f.id} value={f.id}>
                {f.label}
              </option>
            ))}
          </select>
        </Field>
        <div
          className={`dropzone ${over ? "over" : ""}`}
          onDragOver={(e) => {
            e.preventDefault();
            setOver(true);
          }}
          onDragLeave={() => setOver(false)}
          onDrop={(e) => {
            e.preventDefault();
            setOver(false);
            const f = e.dataTransfer.files[0];
            if (f) setFile(f);
          }}
        >
          <FileUp size={20} className="icon-muted" aria-hidden="true" />
          {file ? (
            <span>
              <strong>{file.name}</strong> · {(file.size / 1024).toFixed(1)} KiB
            </span>
          ) : (
            <span>Drop a CSV here or choose a file</span>
          )}
          <input
            ref={input}
            id="up-file"
            type="file"
            accept=".csv,text/csv"
            className="visually-hidden"
            onChange={(e) => setFile(e.target.files?.[0] ?? null)}
          />
          <label htmlFor="up-file" className="btn sm" style={{ cursor: "pointer" }}>
            {file ? "Choose another file" : "Choose file"}
          </label>
          <span className="xs muted">UTF-8, at most 1 MiB and 5,000 rows. A file already imported is refused.</span>
        </div>
        <Field id="up-source" label="Source label" optional>
          <input id="up-source" className="input" maxLength={80} value={sourceLabel} onChange={(e) => setSourceLabel(e.target.value)} placeholder="e.g. Clearing partner, March" />
        </Field>
        <button type="submit" className="btn primary" disabled={!file || upload.isPending}>
          {upload.isPending ? "Importing…" : "Import statement"}
        </button>
      </form>
      <div className="panel-foot stack-sm">
        <span className="small secondary">No statement at hand? Generate one from the last 14 days of postings, with deliberate exceptions.</span>
        {sample.error && <ProblemCallout error={sample.error} />}
        <button type="button" className="btn" onClick={() => sample.mutate()} disabled={sample.isPending}>
          <FileSpreadsheet size={15} aria-hidden="true" /> {sample.isPending ? "Generating…" : "Import generated sample"}
        </button>
      </div>
    </section>
  );
}
