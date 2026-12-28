# Runs the concurrency benchmark against an embedded PostgreSQL 17 and prints measured numbers.
# Results are also written to backend/target/bench/. Usage: .\scripts\bench.ps1 [-Threads 16] [-Transfers 2000] [-HotAccounts 4]
param([int]$Threads = 16, [int]$Transfers = 2000, [int]$HotAccounts = 4)
. "$PSScriptRoot\_common.ps1"
Set-Location $Root
& .\mvnw.cmd -B -pl backend test "-Dtest=LedgerBench" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dbench.threads=$Threads" "-Dbench.transfers=$Transfers" "-Dbench.hotAccounts=$HotAccounts"
if ($LASTEXITCODE -eq 0) { Get-Content (Join-Path $Root "backend\target\bench\latest.txt") }
exit $LASTEXITCODE
