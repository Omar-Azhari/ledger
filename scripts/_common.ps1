# Shared helpers for the local development scripts. Dot-source it: . "$PSScriptRoot\_common.ps1"
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$Data = Join-Path $Root ".devdata"
$Pids = Join-Path $Data "pids"
$Logs = Join-Path $Data "logs"
$DbPort = 54817
$BrokerPort = 29092
$ApiPort = 8817
New-Item -ItemType Directory -Force $Pids, $Logs | Out-Null

function Test-Port([int]$Port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try { $client.Connect("127.0.0.1", $Port); return $true } catch { return $false } finally { $client.Dispose() }
}

function Wait-Port([int]$Port, [string]$Name, [int]$Seconds = 90) {
    for ($i = 0; $i -lt $Seconds; $i++) {
        if (Test-Port $Port) { Write-Host "  $Name is listening on $Port"; return }
        Start-Sleep 1
    }
    throw "$Name did not start on port $Port within $Seconds s. See $Logs"
}

function Get-OwnedProcess([string]$Name) {
    $file = Join-Path $Pids "$Name.pid"
    if (-not (Test-Path $file)) { return $null }
    $procId = [int](Get-Content $file -Raw)
    $p = Get-CimInstance Win32_Process -Filter "ProcessId=$procId" -ErrorAction SilentlyContinue
    if ($p -and $p.CommandLine -like "*ledger*") { return $p }
    Remove-Item $file -Force
    return $null
}

function Start-Owned([string]$Name, [string]$File, [string[]]$Arguments) {
    $p = Start-Process -FilePath $File -ArgumentList $Arguments -WorkingDirectory $Root -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $Logs "$Name.out.log") -RedirectStandardError (Join-Path $Logs "$Name.err.log")
    Set-Content -Path (Join-Path $Pids "$Name.pid") -Value $p.Id -Encoding ascii
    return $p
}

function Get-DevstackClasspath {
    $cp = "devstack\target\classes;devstack\target\lib\*"
    if (-not (Test-Path (Join-Path $Root "devstack\target\lib"))) {
        throw "Devstack is not built. Run: .\mvnw.cmd -B -q package -DskipTests"
    }
    return $cp
}

function Invoke-LedgerCommand([string]$Command, [hashtable]$ExtraEnv = @{}) {
    $jar = Join-Path $Root "backend\target\ledger.jar"
    if (-not (Test-Path $jar)) { throw "API jar missing. Run: .\mvnw.cmd -B -q -pl backend package -DskipTests" }
    $saved = @{}
    $vars = @{ LEDGER_COMMAND = $Command; LEDGER_PORT = "0"; LEDGER_ROLE_RELAY = "false"; LEDGER_ROLE_CONSUMER = "false"; LEDGER_ROLE_API = "false" } + $ExtraEnv
    foreach ($k in $vars.Keys) { $saved[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k, $vars[$k]) }
    try {
        & java -jar $jar 2>&1 | Out-Host
        return $LASTEXITCODE
    } finally {
        foreach ($k in $saved.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    }
}
