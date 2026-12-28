# Seeds the sandbox workspaces if the database is empty. Safe to run repeatedly.
. "$PSScriptRoot\_common.ps1"
exit (Invoke-LedgerCommand "seed")
