import { useEffect, useMemo, useRef, useState } from "react";
import type { Overview } from "../api/types";
import { formatMinor, toBigInt } from "../lib/money";
import { fmtDate, fmtDayMonth } from "../lib/format";

type Day = Overview["volume"][number];

/** Compact axis label for minor-unit amounts, e.g. 12.4k, 1.2M (display only, never used for math). */
function compact(minor: bigint, scale: number): string {
  const major = Number(minor) / 10 ** scale;
  if (major >= 1_000_000) return (major / 1_000_000).toFixed(major >= 10_000_000 ? 0 : 1) + "M";
  if (major >= 1_000) return (major / 1_000).toFixed(major >= 10_000 ? 0 : 1) + "k";
  return major.toFixed(0);
}

function niceMax(max: bigint): bigint {
  if (max <= 0n) return 1n;
  const digits = max.toString().length;
  const pow = 10n ** BigInt(Math.max(0, digits - 1));
  for (const step of [1n, 2n, 5n, 10n]) {
    const candidate = step * pow;
    if (candidate >= max) return candidate;
  }
  return 10n * pow;
}

/**
 * Daily posted volume as single-series columns: one baseline, capped column width, 4px rounded
 * data-ends, recessive grid. Hover or keyboard focus shows the day's amount, count and failures.
 */
export function VolumeChart({ days, scale, currency }: { days: Day[]; scale: number; currency: string }) {
  const [active, setActive] = useState<number | null>(null);
  const wrapRef = useRef<HTMLDivElement>(null);
  const [measured, setMeasured] = useState(720);
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) return;
    const ro = new ResizeObserver((entries) => {
      const w = entries[0]?.contentRect.width;
      if (w && w > 0) setMeasured(Math.round(w));
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, []);
  // Draw at the rendered pixel width so text and marks keep their real size on every screen.
  const width = Math.max(280, measured);
  const height = width < 480 ? 180 : 220;
  const pad = { top: 12, right: 8, bottom: 26, left: 44 };
  const plotW = width - pad.left - pad.right;
  const plotH = height - pad.top - pad.bottom;

  const { max, ticks } = useMemo(() => {
    const raw = days.reduce((m, d) => {
      const v = toBigInt(d.postedAmountMinor);
      return v > m ? v : m;
    }, 0n);
    const top = niceMax(raw);
    return { max: top, ticks: [0n, top / 2n, top] };
  }, [days]);

  const band = plotW / Math.max(1, days.length);
  const barW = Math.min(24, Math.max(3, band - 2));
  const labelEvery = Math.max(1, Math.ceil(days.length / Math.max(2, Math.floor(plotW / 64))));

  const y = (v: bigint) => pad.top + plotH - Number((v * 10_000n) / max) / 10_000 * plotH;
  const activeDay = active !== null ? days[active] : undefined;

  return (
    <div className="chart-wrap" ref={wrapRef}>
      <svg
        className="chart"
        viewBox={`0 0 ${width} ${height}`}
        role="img"
        aria-label={`Daily posted transfer volume in ${currency}, ${days.length} days. Use the table view for exact values.`}
        onMouseLeave={() => setActive(null)}
      >
        {ticks.map((t, i) => (
          <g key={i}>
            <line className="grid" x1={pad.left} x2={width - pad.right} y1={y(t)} y2={y(t)} />
            <text x={pad.left - 8} y={y(t) + 4} textAnchor="end">
              {compact(t, scale)}
            </text>
          </g>
        ))}
        {days.map((d, i) => {
          const v = toBigInt(d.postedAmountMinor);
          const x = pad.left + i * band + (band - barW) / 2;
          const top = y(v);
          const h = Math.max(0, pad.top + plotH - top);
          const r = Math.min(4, h, barW / 2);
          const base = pad.top + plotH;
          const path =
            h <= 0
              ? ""
              : `M${x},${base} L${x},${top + r} Q${x},${top} ${x + r},${top} L${x + barW - r},${top} Q${x + barW},${top} ${x + barW},${top + r} L${x + barW},${base} Z`;
          return (
            <g key={d.day}>
              {path && <path className={`bar ${active === i ? "active" : ""}`} d={path} />}
              {i % labelEvery === 0 && (
                <text x={x + barW / 2} y={height - 8} textAnchor="middle">
                  {fmtDayMonth(d.day)}
                </text>
              )}
              <rect
                className="hit"
                x={pad.left + i * band}
                y={pad.top}
                width={band}
                height={plotH}
                tabIndex={0}
                role="button"
                aria-label={`${fmtDate(d.day)}: ${formatMinor(d.postedAmountMinor, scale)} ${currency} posted in ${d.postedCount} transfers, ${d.failedCount} failed or rejected`}
                onMouseEnter={() => setActive(i)}
                onFocus={() => setActive(i)}
                onBlur={() => setActive(null)}
              />
            </g>
          );
        })}
        <line className="baseline" x1={pad.left} x2={width - pad.right} y1={pad.top + plotH} y2={pad.top + plotH} />
      </svg>
      {activeDay && active !== null && (
        <div
          className="chart-tooltip"
          style={{
            left: `${((pad.left + active * band + band / 2) / width) * 100}%`,
            top: `${(y(toBigInt(activeDay.postedAmountMinor)) / height) * 100}%`,
          }}
          aria-hidden="true"
        >
          <div className="t">{fmtDate(activeDay.day)}</div>
          <div className="r">
            <span>Posted</span>
            <span className="num">
              {formatMinor(activeDay.postedAmountMinor, scale)} {currency}
            </span>
          </div>
          <div className="r">
            <span>Transfers</span>
            <span className="num">{activeDay.postedCount}</span>
          </div>
          <div className="r">
            <span>Failed or rejected</span>
            <span className="num">{activeDay.failedCount}</span>
          </div>
        </div>
      )}
    </div>
  );
}
