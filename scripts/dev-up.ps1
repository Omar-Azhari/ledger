# Starts the local stack without Docker: PostgreSQL 17 (embedded binaries), a KRaft Kafka broker,
# the API (all roles) and, unless -NoWeb, the Vite dev server. Data persists in .devdata/.
# Usage: .\scripts\dev-up.ps1 [-Build] [-NoWeb] [-DbOnly]   (-DbOnly starts PostgreSQL only, for reset.ps1)
param([switch]$Build, [switch]$NoWeb, [switch]$DbOnly)
. "$PSScriptRoot\_common.ps1"
Set-Location $Root

if ($Build -or -not (Test-Path "backend\target\ledger.jar") -or -not (Test-Path "devstack\target\lib")) {
    Write-Host "Building backend and devstack..."
    & .\mvnw.cmd -B -q package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Build failed" }
}
$cp = Get-DevstackClasspath

if (Test-Port $DbPort) { Write-Host "  PostgreSQL already listening on $DbPort" }
else {
    Write-Host "Starting PostgreSQL on $DbPort..."
    Start-Owned "postgres" "java" @("-cp", $cp, "dev.ledger.devstack.DevPostgres", ".devdata/postgres", "$DbPort") | Out-Null
    Wait-Port $DbPort "PostgreSQL"
}
if ($DbOnly) { Write-Host "PostgreSQL only (-DbOnly)."; exit 0 }

if (Test-Port $BrokerPort) { Write-Host "  Kafka already listening on $BrokerPort" }
else {
    Write-Host "Starting Kafka on $BrokerPort..."
    Start-Owned "broker" "java" @("-cp", $cp, "dev.ledger.devstack.DevBroker", ".devdata/kafka", "$BrokerPort") | Out-Null
    Wait-Port $BrokerPort "Kafka"
}

if (Test-Port $ApiPort) { Write-Host "  API already listening on $ApiPort" }
else {
    # Run from a copy so rebuilding the jar while the API runs does not fail on a locked file.
    $run = Join-Path $Data "run"
    New-Item -ItemType Directory -Force $run | Out-Null
    Copy-Item "backend\target\ledger.jar" (Join-Path $run "ledger.jar") -Force
    Write-Host "Starting API on $ApiPort..."
    Start-Owned "api" "java" @("-jar", ".devdata\run\ledger.jar") | Out-Null
    Wait-Port $ApiPort "API" 120
}

if (-not $NoWeb) {
    if (Test-Port 5817) { Write-Host "  Web dev server already listening on 5817" }
    else {
        if (-not (Test-Path "web\node_modules")) { Push-Location web; npm ci --no-audit --no-fund; Pop-Location }
        Write-Host "Starting web dev server on 5817..."
        Start-Owned "web" "node" @("web\node_modules\vite\bin\vite.js", "web", "--port", "5817", "--strictPort") | Out-Null
        Wait-Port 5817 "Web"
    }
}
Write-Host ""
Write-Host "Ledger is up. Web: http://localhost:5817  API: http://localhost:$ApiPort  OpenAPI: http://localhost:$ApiPort/swagger-ui.html"
Write-Host "Stop everything with .\scripts\dev-down.ps1"
