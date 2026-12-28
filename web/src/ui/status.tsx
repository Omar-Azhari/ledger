import type { Account, Transfer } from "../api/types";
import { Badge, type Tone } from "./primitives";

const transferTone: Record<Transfer["state"], Tone> = {
  POSTED: "ok",
  PENDING_REVIEW: "warn",
  REJECTED: "bad",
  FAILED: "bad",
  REVERSED: "rev",
};

const transferLabel: Record<Transfer["state"], string> = {
  POSTED: "Posted",
  PENDING_REVIEW: "In review",
  REJECTED: "Rejected",
  FAILED: "Failed",
  REVERSED: "Reversed",
};

export function TransferState({ state }: { state: Transfer["state"] }) {
  return (
    <Badge tone={transferTone[state]} dot>
      {transferLabel[state]}
    </Badge>
  );
}

export function AccountStatus({ status }: { status: Account["status"] }) {
  const tone: Tone = status === "ACTIVE" ? "ok" : status === "FROZEN" ? "info" : "muted";
  const label = status === "ACTIVE" ? "Active" : status === "FROZEN" ? "Frozen" : "Closed";
  return (
    <Badge tone={tone} dot>
      {label}
    </Badge>
  );
}

export function ReconStatus({ value }: { value: Transfer["reconciliation"] | string }) {
  switch (value) {
    case "MATCHED":
      return <Badge tone="ok">Matched</Badge>;
    case "EXCEPTION":
      return <Badge tone="warn">Exception</Badge>;
    case "UNRECONCILED":
      return <Badge>Unreconciled</Badge>;
    case "DISMISSED":
      return <Badge>Dismissed</Badge>;
    default:
      return <span className="muted">—</span>;
  }
}

export function SeverityBadge({ severity }: { severity: string }) {
  const tone: Tone = severity === "HIGH" ? "bad" : severity === "MEDIUM" ? "warn" : "info";
  return <Badge tone={tone}>{severity.charAt(0) + severity.slice(1).toLowerCase()}</Badge>;
}

export function CaseStatus({ status }: { status: string }) {
  switch (status) {
    case "OPEN":
      return <Badge tone="warn" dot>Open</Badge>;
    case "APPROVED":
      return <Badge tone="ok" dot>Approved</Badge>;
    case "REJECTED":
      return <Badge tone="bad" dot>Rejected</Badge>;
    case "AUTO_REJECTED":
      return <Badge tone="bad" dot>Auto-rejected</Badge>;
    default:
      return <Badge>{status}</Badge>;
  }
}

export function EventStatus({ status }: { status: string }) {
  if (status === "PUBLISHED") return <Badge tone="ok" dot>Published</Badge>;
  if (status === "PENDING") return <Badge tone="warn" dot>Pending</Badge>;
  return <Badge tone="bad" dot>Dead</Badge>;
}

export function RoleBadge({ role }: { role: string }) {
  return <Badge tone="info">{role.charAt(0) + role.slice(1).toLowerCase()}</Badge>;
}
