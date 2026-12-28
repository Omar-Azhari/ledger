# Drops every table in the local sandbox database, migrates again and reseeds.
# Refuses unless -Yes is given and the API is stopped. Only for synthetic local data.
param([switch]$Yes)
. "$PSScriptRoot\_common.ps1"
if (-not $Yes) { throw "This deletes all local sandbox data. Re-run with -Yes to confirm." }
if (Test-Port $ApiPort) { throw "Stop the API first: .\scripts\dev-down.ps1, then .\scripts\dev-up.ps1 -DbOnly." }
exit (Invoke-LedgerCommand "reset" @{ LEDGER_RESET_CONFIRM = "reset-sandbox-data"; LEDGER_DEMO_MODE = "true" })
