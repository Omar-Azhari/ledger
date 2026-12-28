# Stops or starts the Kafka broker to demonstrate an outage and recovery. Transfers keep posting
# while it is down; their events wait in the outbox and are published once it is back.
# Usage: .\scripts\broker.ps1 stop|start|status [-Compose]
param([Parameter(Mandatory)][ValidateSet("stop", "start", "status")][string]$Action, [switch]$Compose)
. "$PSScriptRoot\_common.ps1"
Set-Location $Root
if ($Compose) {
    if ($Action -eq "status") { docker compose ps broker } else { docker compose $Action broker }
    exit $LASTEXITCODE
}
switch ($Action) {
    "status" { if (Test-Port $BrokerPort) { "broker: up on $BrokerPort" } else { "broker: down" } }
    "stop" {
        if (-not (Test-Port $BrokerPort)) { "broker already down"; break }
        New-Item -ItemType File -Force (Join-Path $Data "kafka.stop") | Out-Null
        for ($i = 0; $i -lt 60 -and (Test-Port $BrokerPort); $i++) { Start-Sleep 1 }
        if (Test-Port $BrokerPort) { throw "broker did not stop" } else { "broker stopped" }
    }
    "start" {
        if (Test-Port $BrokerPort) { "broker already up"; break }
        Start-Owned "broker" "java" @("-cp", (Get-DevstackClasspath), "dev.ledger.devstack.DevBroker", ".devdata/kafka", "$BrokerPort") | Out-Null
        Wait-Port $BrokerPort "Kafka"
    }
}
