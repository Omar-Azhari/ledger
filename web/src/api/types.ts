// Mirrors the backend records. Amounts are minor-unit digit strings; timestamps are ISO-8601 UTC.

export type Role = "VIEWER" | "OPERATOR" | "REVIEWER" | "ADMIN";
export type TransferState = "PENDING_REVIEW" | "POSTED" | "REJECTED" | "FAILED" | "REVERSED";

export interface Page<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface Membership {
  workspaceId: string;
  slug: string;
  name: string;
  baseCurrency: string;
  role: Role;
}

export interface SessionView {
  user: { id: string; email: string; displayName: string };
  memberships: Membership[];
  demoMode: boolean;
  csrfToken: string;
}

export interface DemoInfo {
  demoMode: boolean;
  users: { email: string; displayName: string; roles: string }[];
}

export interface Currency {
  code: string;
  scale: number;
  name: string;
}

export interface Account {
  id: string;
  code: string;
  name: string;
  type: "CUSTOMER" | "FUNDING";
  normalSide: "DEBIT" | "CREDIT";
  currency: string;
  scale: number;
  status: "ACTIVE" | "FROZEN" | "CLOSED";
  statusReason: string | null;
  statusChangedAt: string | null;
  systemAccount: boolean;
  postedMinor: string;
  heldMinor: string;
  availableMinor: string;
  createdAt: string;
  lastActivityAt: string | null;
}

export interface Entry {
  lineId: string;
  journalId: string;
  journalReference: string;
  journalKind: string;
  postedAt: string;
  description: string;
  transferId: string;
  transferReference: string;
  side: "DEBIT" | "CREDIT";
  debitMinor: string | null;
  creditMinor: string | null;
  runningMinor: string;
  counterpartyCode: string | null;
  counterpartyName: string | null;
}

export interface AccountRef {
  id: string;
  code: string;
  name: string;
  type: string;
  status: string;
}

export interface Transfer {
  id: string;
  reference: string;
  kind: "TRANSFER" | "FUNDING";
  state: TransferState;
  source: AccountRef;
  destination: AccountRef;
  currency: string;
  scale: number;
  amountMinor: string;
  memo: string | null;
  externalReference: string | null;
  failureCode: string | null;
  failureDetail: string | null;
  idempotencyKey: string;
  createdById: string;
  createdByName: string;
  createdAt: string;
  updatedAt: string;
  postedAt: string | null;
  reversedAt: string | null;
  risk: { caseId: string; status: string; severity: string } | null;
  reconciliation: "MATCHED" | "EXCEPTION" | "UNRECONCILED" | "NOT_APPLICABLE";
}

export interface Finding {
  rule: string;
  severity: "LOW" | "MEDIUM" | "HIGH";
  action: "REVIEW" | "BLOCK";
  explanation: string;
}

export interface Preview {
  valid: boolean;
  problems: { field: string | null; code: string; message: string }[];
  predictedOutcome: string;
  sourceAvailableMinor: string | null;
  sourceAvailableAfterMinor: string | null;
  scale: number;
  riskFindings: Finding[];
}

export interface JournalLine {
  lineNo: number;
  accountId: string;
  accountCode: string;
  accountName: string;
  accountType: string;
  currency: string;
  side: "DEBIT" | "CREDIT";
  amountMinor: string;
}

export interface Journal {
  id: string;
  reference: string;
  kind: "FUNDING" | "TRANSFER" | "REVERSAL";
  description: string;
  postedAt: string;
  transferId: string;
  transferReference: string;
  reversesReference: string | null;
  reversedByReference: string | null;
  createdByName: string | null;
  lines: JournalLine[];
  totals: { currency: string; debitsMinor: string; creditsMinor: string; balanced: boolean }[];
  balanced: boolean;
}

export interface IntegrityReport {
  checkedAt: string;
  journals: number;
  lines: number;
  unbalancedJournals: number;
  projectionDrift: number;
  driftSamples: { accountId: string; code: string; projectedPosted: string; journalPosted: string; projectedHeld: string; activeHeld: string }[];
  trialBalance: { currency: string; debitsMinor: string; creditsMinor: string; balanced: boolean }[];
  negativeBalances: number;
  orphanPostedTransfers: number;
  healthy: boolean;
}

export interface EventView {
  id: string;
  eventType: string;
  eventVersion: number;
  aggregateType: string;
  aggregateId: string;
  status: "PENDING" | "PUBLISHED" | "DEAD";
  attempts: number;
  publishCount: number;
  nextAttemptAt: string | null;
  lastError: string | null;
  createdAt: string;
  publishedAt: string | null;
  payload: Record<string, unknown>;
  consumer: { processedAt: string; duplicateCount: number } | null;
}

export interface Receipt {
  id: string;
  eventId: string;
  transferId: string;
  accountId: string;
  accountCode: string;
  kind: "DEBIT_ADVICE" | "CREDIT_ADVICE";
  amountMinor: string;
  currency: string;
  body: string;
  createdAt: string;
}

export interface AuditEntry {
  id: number;
  workspaceId: string | null;
  actorUserId: string | null;
  actorLabel: string;
  action: string;
  targetType: string;
  targetId: string | null;
  requestId: string | null;
  details: Record<string, unknown> | null;
  createdAt: string;
}

export interface TransferTrace {
  transfer: Transfer;
  journals: Journal[];
  attempts: { id: number; outcome: "CREATED" | "REPLAYED" | "CONFLICT"; requestHash: string; actorName: string; requestId: string | null; receivedAt: string }[];
  riskCase: {
    id: string;
    status: string;
    severity: string;
    ruleVersion: number;
    findings: Finding[];
    createdAt: string;
    decidedByName: string | null;
    decidedAt: string | null;
    decisionReason: string | null;
    outcomeDetail: string | null;
  } | null;
  hold: { id: string; status: "ACTIVE" | "CAPTURED" | "RELEASED"; amountMinor: string; createdAt: string; resolvedAt: string | null } | null;
  events: EventView[];
  receipts: Receipt[];
  reconciliation: {
    status: string;
    method: string | null;
    statementLineId: string | null;
    lineNo: number;
    importFileName: string | null;
    importId: string | null;
    matchedByName: string | null;
    reason: string | null;
    matchedAt: string | null;
  } | null;
  audit: AuditEntry[];
}

export interface RiskCase {
  id: string;
  status: "OPEN" | "APPROVED" | "REJECTED" | "AUTO_REJECTED";
  severity: "LOW" | "MEDIUM" | "HIGH";
  ruleVersion: number;
  findings: Finding[];
  createdAt: string;
  decidedById: string | null;
  decidedByName: string | null;
  decidedAt: string | null;
  decisionReason: string | null;
  outcomeDetail: string | null;
  transfer: Transfer;
  sourceAvailableMinor: string | null;
  canDecide: boolean;
  cannotDecideReason: string | null;
}

export interface RiskRules {
  largeAmount: { enabled: boolean; thresholdMinor: Record<string, string>; severity: Finding["severity"]; action: Finding["action"] };
  velocity: { enabled: boolean; maxTransfers: number; windowMinutes: number; severity: Finding["severity"]; action: Finding["action"] };
  repeatedFailures: { enabled: boolean; maxFailures: number; windowMinutes: number; severity: Finding["severity"]; action: Finding["action"] };
  newCounterparty: { enabled: boolean; minAmountMinor: Record<string, string>; severity: Finding["severity"]; action: Finding["action"] };
}

export interface RuleVersion {
  version: number;
  rules: RiskRules;
  comment: string;
  createdBy: string;
  createdByName: string;
  createdAt: string;
}

export interface Overview {
  from: string;
  to: string;
  currency: string;
  scale: number;
  currencies: string[];
  health: {
    unbalancedJournals: number;
    projectionDrift: number;
    pendingReview: number;
    reconciliationExceptions: number;
    processedEvents: number;
    outboxPending: number;
    outboxDead: number;
    consumerDeadLetters: number;
    ledgerHealthy: boolean;
    checkedAt: string;
  };
  totals: { postedCount: number; postedAmountMinor: string; failedCount: number; heldCount: number; reversedCount: number };
  volume: { day: string; postedCount: number; postedAmountMinor: string; failedCount: number }[];
  exceptions: { kind: string; severity: string; title: string; detail: string | null; at: string | null; targetType: string; targetId: string | null }[];
  provenance: string;
}

export interface ImportSummary {
  id: string;
  format: string;
  sourceLabel: string;
  fileName: string;
  sha256: string;
  rowCount: number;
  errorCount: number;
  periodStart: string | null;
  periodEnd: string | null;
  importedByName: string;
  createdAt: string;
  matched: number;
  exceptions: number;
  dismissed: number;
}

export interface Candidate {
  transferId: string;
  reference: string;
  amountMinor: string;
  currency: string;
  postedAt: string;
  sourceCode: string;
  destinationCode: string;
}

export interface StatementLine {
  id: string;
  lineNo: number;
  valueDate: string;
  reference: string | null;
  description: string;
  currency: string;
  amountMinor: string;
  status: "MATCHED" | "EXCEPTION" | "DISMISSED";
  exceptionCode: string | null;
  exceptionDetail: string | null;
  candidates: Candidate[] | null;
  matchedTransferId: string | null;
  matchedTransferReference: string | null;
  matchMethod: "AUTO" | "MANUAL" | null;
  resolvedByName: string | null;
  resolvedAt: string | null;
  resolutionNote: string | null;
}

export interface ImportDetail {
  summary: ImportSummary;
  lines: StatementLine[];
  rowErrors: { lineNo: number; field: string | null; message: string }[];
  unmatchedLedger: { transferId: string; reference: string; currency: string; amountMinor: string; postedAt: string; sourceCode: string; destinationCode: string }[];
  totals: { currency: string; statementMinor: string; matchedMinor: string; exceptionMinor: string; dismissedMinor: string; ledgerUnmatchedMinor: string }[];
}

export interface StatementFormat {
  id: string;
  label: string;
  header: string[];
  dateFormat: string;
}

export interface EventsSummary {
  counts: { pending: number; published: number; dead: number; processed: number; duplicatesSuppressed: number; deadLetters: number; receipts: number };
  components: { component: string; instance: string; healthy: boolean; detail: string | null; updatedAt: string }[];
  broker: {
    reachable: boolean;
    bootstrap: string;
    brokers: number;
    error: string | null;
    consumerGroup: string;
    totalLag: number;
    partitions: { partition: number; endOffset: number; committedOffset: number; lag: number }[];
    checkedAt: string;
  };
}

export interface ConsumerView {
  inbox: { eventId: string; eventType: string; firstProcessedAt: string; lastSeenAt: string; duplicateCount: number }[];
  deadLetters: { id: number; eventId: string | null; topic: string; partition: number; offset: number; error: string; payloadExcerpt: string | null; createdAt: string }[];
  receipts: Receipt[];
}

export interface WorkspaceSettings {
  id: string;
  name: string;
  yourRole: Role;
  members: { userId: string; email: string; displayName: string; role: Role; since: string }[];
  currencies: Currency[];
  demoMode: boolean;
  limits: {
    maxTransferMinor: string;
    maxStatementBytes: number;
    maxStatementRows: number;
    reversalWindowDays: number;
    loginAttemptsPerMinute: number;
    mutationsPerMinute: number;
  };
}
