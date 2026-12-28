import { Link } from "react-router";
import { CheckCircle2, CircleAlert } from "lucide-react";
import type { Journal } from "../api/types";
import { fmtDateTime } from "../lib/format";
import { Money, RefId } from "./primitives";

const kindLabel: Record<Journal["kind"], string> = {
  FUNDING: "Funding",
  TRANSFER: "Transfer",
  REVERSAL: "Reversal",
};

/** One journal: its lines in debit/credit columns and a per-currency balance check. */
export function JournalCard({ journal, base, scale, showTransfer = false }: { journal: Journal; base: string; scale: number; showTransfer?: boolean }) {
  return (
    <div className="journal">
      <div className="journal-head">
        <span className="row" style={{ gap: 8 }}>
          <RefId value={journal.reference} copy label="journal reference" />
          <span className="tag">{kindLabel[journal.kind]}</span>
          {journal.reversesReference && <span className="small muted">reverses {journal.reversesReference}</span>}
          {journal.reversedByReference && <span className="small muted">reversed by {journal.reversedByReference}</span>}
        </span>
        <span className="small muted">
          {fmtDateTime(journal.postedAt)}
          {journal.createdByName ? ` · ${journal.createdByName}` : ""}
        </span>
      </div>
      <div className="table-wrap">
        <table className="data">
          <caption className="visually-hidden">
            Lines of journal {journal.reference}: {journal.description}
          </caption>
          <thead>
            <tr>
              <th scope="col" style={{ width: 36 }}>
                #
              </th>
              <th scope="col">Account</th>
              <th scope="col" className="r">
                Debit
              </th>
              <th scope="col" className="r">
                Credit
              </th>
            </tr>
          </thead>
          <tbody>
            {journal.lines.map((l) => (
              <tr key={l.lineNo}>
                <td className="muted num">{l.lineNo}</td>
                <td>
                  <Link to={`${base}/accounts/${l.accountId}`} className="row-link">
                    {l.accountName}
                  </Link>{" "}
                  <span className="mono xs muted">{l.accountCode}</span>
                </td>
                <td className="r">{l.side === "DEBIT" ? <Money minor={l.amountMinor} scale={scale} currency={l.currency} /> : ""}</td>
                <td className="r">{l.side === "CREDIT" ? <Money minor={l.amountMinor} scale={scale} currency={l.currency} /> : ""}</td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            {journal.totals.map((t) => (
              <tr key={t.currency}>
                <td />
                <td>
                  <span className="row" style={{ gap: 6 }}>
                    {t.balanced ? <CheckCircle2 size={14} className="icon-ok" aria-hidden="true" /> : <CircleAlert size={14} className="icon-bad" aria-hidden="true" />}
                    {t.balanced ? "Balanced" : "Not balanced"} · {t.currency}
                  </span>
                </td>
                <td className="r">
                  <Money minor={t.debitsMinor} scale={scale} showCurrency={false} />
                </td>
                <td className="r">
                  <Money minor={t.creditsMinor} scale={scale} showCurrency={false} />
                </td>
              </tr>
            ))}
          </tfoot>
        </table>
      </div>
      <div className="panel-foot" style={{ padding: "8px 12px" }}>
        {journal.description}
        {showTransfer && journal.transferId && (
          <>
            {" · "}
            <Link to={`${base}/transfers/${journal.transferId}`}>{journal.transferReference}</Link>
          </>
        )}
      </div>
    </div>
  );
}
