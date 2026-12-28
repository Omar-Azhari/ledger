# Demonstrates broker outage and recovery against the running local stack:
#   1. stop the Kafka broker
#   2. post a transfer; it commits, and its event waits in the outbox
#   3. start the broker; the relay publishes the backlog and the consumer writes the receipt
# Prints what it observes at each step. Usage: .\scripts\demo-broker-outage.ps1 [-Compose]
param(
    [string]$Base = "http://localhost:8817",
    [string]$Email = "lena.fischer@aldermoor.test",
    [string]$Password = $(if ($env:LEDGER_DEMO_PASSWORD) { $env:LEDGER_DEMO_PASSWORD } else { "sandbox-demo-2026" }),
    [switch]$Compose
)
. "$PSScriptRoot\_common.ps1"
$s = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$token = (Invoke-RestMethod -Uri "$Base/api/auth/csrf" -WebSession $s).token
$headers = @{ "X-XSRF-TOKEN" = $token }
Invoke-RestMethod -Method Post -Uri "$Base/api/auth/login" -WebSession $s -ContentType "application/json" -Headers $headers `
    -Body (@{ email = $Email; password = $Password } | ConvertTo-Json) | Out-Null
$token = (Invoke-RestMethod -Uri "$Base/api/auth/csrf" -WebSession $s).token
$headers = @{ "X-XSRF-TOKEN" = $token }
$ws = (Invoke-RestMethod -Uri "$Base/api/auth/session" -WebSession $s).memberships[0].workspaceId
function Get-Pipeline { Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/events/summary" -WebSession $s }
function Show([string]$Label) {
    $e = Get-Pipeline
    "{0,-28} broker={1,-5} waiting={2,-3} published={3,-5} processed={4,-5} receipts={5}" -f $Label, $e.broker.reachable,
        $e.counts.pending, $e.counts.published, $e.counts.processed, $e.counts.receipts
}

Show "before"
if ($Compose) { & "$PSScriptRoot\broker.ps1" stop -Compose } else { & "$PSScriptRoot\broker.ps1" stop }
Start-Sleep 3
Show "broker stopped"

$accounts = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/accounts?type=CUSTOMER" -WebSession $s
$src = $accounts | Where-Object { $_.code -eq "2100-0003" }
$dst = $accounts | Where-Object { $_.code -eq "2100-0002" }
$key = "outage-demo-" + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$body = @{ sourceAccountId = $src.id; destinationAccountId = $dst.id; currency = "USD"; amountMinor = "2500"; memo = "Broker outage demo" } | ConvertTo-Json
$h = $headers.Clone(); $h["Idempotency-Key"] = $key
$sw = [Diagnostics.Stopwatch]::StartNew()
$t = Invoke-RestMethod -Method Post -Uri "$Base/api/workspaces/$ws/transfers" -WebSession $s -ContentType "application/json" -Headers $h -Body $body
"posted {0} state={1} in {2} ms while the broker was down" -f $t.reference, $t.state, $sw.ElapsedMilliseconds
Start-Sleep 2
Show "after posting"

if ($Compose) { & "$PSScriptRoot\broker.ps1" start -Compose } else { & "$PSScriptRoot\broker.ps1" start }
$sw.Restart()
for ($i = 0; $i -lt 90; $i++) {
    Start-Sleep 1
    $trace = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/transfers/$($t.id)" -WebSession $s
    $e = Get-Pipeline
    if ($e.counts.pending -eq 0 -and $e.broker.reachable) { break }
}
Show "broker restarted"
"backlog drained {0} s after the broker started" -f [int]$sw.Elapsed.TotalSeconds
$integ = Invoke-RestMethod -Uri "$Base/api/workspaces/$ws/integrity" -WebSession $s
"integrity healthy=$($integ.healthy) unbalanced=$($integ.unbalancedJournals) drift=$($integ.projectionDrift)"
