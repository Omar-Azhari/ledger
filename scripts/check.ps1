# Runs the same checks as CI, locally: backend tests, web lint, typecheck, unit tests, build and
# dependency audit. E2E needs the stack running: add -E2E after .\scripts\dev-up.ps1.
param([switch]$E2E)
. "$PSScriptRoot\_common.ps1"
Set-Location $Root
$results = [ordered]@{}
function Step([string]$Name, [scriptblock]$Block) {
    Write-Host "== $Name"
    & $Block
    $results[$Name] = if ($LASTEXITCODE -eq 0) { "ok" } else { "FAILED ($LASTEXITCODE)" }
}
Step "backend verify" { .\mvnw.cmd -B -q -pl backend verify }
Push-Location web
Step "web lint" { npm run lint --silent }
Step "web typecheck" { npm run typecheck --silent }
Step "web unit tests" { npm test --silent }
Step "web build" { npm run build --silent }
Step "web audit" { npm audit --omit=dev --audit-level=high }
if ($E2E) { Step "web e2e" { npx playwright test --project=chromium } }
Pop-Location
$results.GetEnumerator() | ForEach-Object { "{0,-16} {1}" -f $_.Key, $_.Value }
if ($results.Values -match "FAILED") { exit 1 }
