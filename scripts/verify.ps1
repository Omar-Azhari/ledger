# Runs the ledger integrity check against the configured database and prints the report.
# Exit code 0 = every invariant holds, 2 = at least one failed.
. "$PSScriptRoot\_common.ps1"
exit (Invoke-LedgerCommand "verify")
