# Signs in as a demo user and calls the main read endpoints. Prints a short summary.
# Usage: .\scripts\smoke.ps1 [-Base http://localhost:8817] [-Email ada.okafor@aldermoor.test]
param(
    [string]$Base = "http://localhost:8817",
    [string]$Email = "ada.okafor@aldermoor.test",
    [string]$Password = $(if ($env:LEDGER_DEMO_PASSWORD) { $env:LEDGER_DEMO_PASSWORD } else { "sandbox-demo-2026" })
)
$ErrorActionPreference = "Stop"
$s = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$csrf = Invoke-RestMethod -Uri "$Base/api/auth/csrf" -WebSession $s
$token = $csrf.token
$body = @{ email = $Email; password = $Password } | ConvertTo-Json
$login = Invoke-RestMethod -Method Post -Uri "$Base/api/auth/login" -WebSession $s -ContentType "application/json" `
    -Headers @{ "X-XSRF-TOKEN" = $token } -Body $body
$session = Invoke-RestMethod -Uri "$Base/api/auth/session" -WebSession $s
$ws = $session.memberships[0].workspaceId
"signed in as $($session.user.displayName); workspace $($session.memberships[0].name) ($($session.memberships[0].role))"
$ov = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/overview" -WebSession $s
"overview: healthy=$($ov.health.ledgerHealthy) pendingReview=$($ov.health.pendingReview) reconExceptions=$($ov.health.reconciliationExceptions) outboxPending=$($ov.health.outboxPending) posted=$($ov.totals.postedCount)"
$acc = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/accounts" -WebSession $s
"accounts: $(@($acc).Count)"
$tr = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/transfers?size=5" -WebSession $s
"transfers total: $($tr.total)"
$integ = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/integrity" -WebSession $s
"integrity: healthy=$($integ.healthy) journals=$($integ.journals) unbalanced=$($integ.unbalancedJournals) drift=$($integ.projectionDrift)"
$cases = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/risk/cases" -WebSession $s
"open risk cases: $($cases.total)"
$imports = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/reconciliation/imports" -WebSession $s
"recon imports: $($imports.total)"
$ev = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/events/summary" -WebSession $s
"events: $($ev | ConvertTo-Json -Compress -Depth 4)"
