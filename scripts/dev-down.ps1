# Stops the processes started by dev-up.ps1 (and only those). Databases shut down cleanly via
# their stop files, so data in .devdata/ is kept.
. "$PSScriptRoot\_common.ps1"
foreach ($name in @("web", "api")) {
    $p = Get-OwnedProcess $name
    if ($p) { Write-Host "Stopping $name (pid $($p.ProcessId))"; Stop-Process -Id $p.ProcessId -Force; Remove-Item (Join-Path $Pids "$name.pid") -Force }
}
foreach ($pair in @(@("broker", "kafka", $BrokerPort), @("postgres", "postgres", $DbPort))) {
    $name, $dir, $port = $pair
    if (Test-Port $port) {
        Write-Host "Stopping $name"
        New-Item -ItemType File -Force (Join-Path $Data "$dir.stop") | Out-Null
        for ($i = 0; $i -lt 60 -and (Test-Port $port); $i++) { Start-Sleep 1 }
        if (Test-Port $port) { Write-Warning "$name still listening on $port" }
    }
    Remove-Item (Join-Path $Pids "$name.pid") -Force -ErrorAction SilentlyContinue
}
Write-Host "Stopped."
