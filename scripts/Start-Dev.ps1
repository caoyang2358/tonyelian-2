param(
    [switch]$SkipBuild,
    [switch]$ExternalDatabase
)
. "$PSScriptRoot/Common.ps1"
New-Item -ItemType Directory -Path (Join-Path $LocalRoot 'logs') -Force | Out-Null
$runningBackend = Get-OwnedProcess 'backend'
$runningFrontend = Get-OwnedProcess 'frontend'
if ($ExternalDatabase) {
    Import-DevelopmentEnvironment
    # External databases are never initialized, seeded or migrated by this startup script.
    $env:PHASE2_DEMO_READINGS_ENABLED = 'false'
    $env:PHASE2_METER_READING_ENABLED = 'false'
    $env:PHASE2_ENERGY_COVERAGE_VERIFIED = 'false'
    $env:PHASE2_RUN_MIGRATIONS = 'false'
} else {
    & "$PSScriptRoot/Initialize-Database.ps1"
    Import-DevelopmentEnvironment
    $env:PHASE2_RUN_MIGRATIONS = 'true'
    $env:PHASE2_METER_READING_ENABLED = 'true'
    $env:PHASE2_METER_READING_SIM_START = '2026-01-01T00:00:00'
    $env:PHASE2_ENERGY_COVERAGE_VERIFIED = 'true'
}
$sessionPath = Join-Path $LocalRoot 'dev-session.json'
$hasher = [System.Security.Cryptography.SHA256]::Create()
try {
    $configuration = @($env:DB_HOST,$env:DB_PORT,$env:DB_NAME,$env:DB_USER,$env:DB_PASSWORD,$env:SERVER_PORT,[string][bool]$ExternalDatabase) -join '|'
    $fingerprint = [BitConverter]::ToString($hasher.ComputeHash($script:Utf8.GetBytes($configuration))).Replace('-','')
} finally { $hasher.Dispose() }
if ($runningBackend -or $runningFrontend) {
    if (-not (Test-Path -LiteralPath $sessionPath)) { throw 'Running session metadata is absent. Run Stop-Dev.ps1 before starting again.' }
    $session = [System.IO.File]::ReadAllText($sessionPath) | ConvertFrom-Json
    if ($session.configurationFingerprint -ne $fingerprint) { throw 'Database/startup configuration changed. Run Stop-Dev.ps1 before applying the new configuration.' }
    Write-Host 'Reusing this project''s running services; build skipped. Any missing service will be started.'
} elseif (-not $SkipBuild) {
    & "$PSScriptRoot/Build-Project.ps1"
}
$jarPath = Join-Path $ProjectRoot 'backend/target/copper-phase2-backend-0.1.0-SNAPSHOT.jar'
$vitePath = Join-Path $ProjectRoot 'frontend/node_modules/vite/bin/vite.js'
if (-not (Test-Path -LiteralPath $jarPath) -or -not (Test-Path -LiteralPath $vitePath)) { throw 'Build outputs or dependencies are absent. Run Build-Project.ps1 first, or omit -SkipBuild.' }
if (-not (Get-OwnedProcess 'backend')) {
    if (Test-LocalPort 18280) { throw 'Backend port 18280 is occupied by another process.' }
    $javaPath = (Get-Command java -ErrorAction Stop).Source
    Write-Utf8File $sessionPath (@{ configurationFingerprint = $fingerprint; externalDatabase = [bool]$ExternalDatabase } | ConvertTo-Json)
    $backendProcess = Start-Process -FilePath $javaPath -ArgumentList @('-jar',('"' + $jarPath + '"'),'--server.address=127.0.0.1') -WorkingDirectory (Join-Path $ProjectRoot 'backend') -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $LocalRoot 'logs/backend.log') -RedirectStandardError (Join-Path $LocalRoot 'logs/backend-error.log')
    Save-OwnedProcess 'backend' $backendProcess $javaPath
}
Wait-Http 'http://127.0.0.1:18280/api/v1/health/ready'
if (-not $ExternalDatabase) {
    # Rule tables exist only after Flyway has completed in the backend.
    $demoRules = [System.IO.File]::ReadAllText((Join-Path $ProjectRoot 'database/dev/004_demo_alert_rules.sql'))
    [void](Invoke-MySql (Join-Path (Get-MySqlLocalAlias) 'database-admin.cnf') $demoRules 'copper_phase2_dev')
    # HTTP readiness can precede ApplicationReadyEvent's first reading backfill.
    # Wait for the demo data before reporting successful startup/opening the frontend.
    $demoAdmin = Join-Path (Get-MySqlLocalAlias) 'database-admin.cnf'
    $demoUntil = Invoke-MySql $demoAdmin "SELECT DATE_FORMAT(NOW(), '%Y-%m-%d %H:00:00');" 'copper_phase2_dev'
    $pendingSql = @"
SELECT COUNT(*) FROM dim_sensor s
JOIN dim_workshop w ON w.workshop_id = s.energy_workshop_id
JOIN dim_energy_type t ON t.energy_type_id = s.energy_type_id AND t.enabled = 1
WHERE w.workshop_code IN ('WS-ROD','WS-WIRE') AND s.enabled = 1
  AND s.energy_scope_type = 'WORKSHOP' AND s.parent_energy_sensor_id IS NULL
  AND t.energy_code IN ('ELECTRICITY','WATER','COAL_GAS')
  AND NOT EXISTS (SELECT 1 FROM p2_meter_reading r WHERE r.sensor_id = s.sensor_id AND r.reading_source <> 'SIMULATED')
  AND (NOT EXISTS (SELECT 1 FROM p2_meter_reading r WHERE r.sensor_id = s.sensor_id AND r.reading_at = '2026-01-01 00:00:00')
    OR NOT EXISTS (SELECT 1 FROM p2_meter_reading r WHERE r.sensor_id = s.sensor_id AND r.reading_at >= '$demoUntil'));
"@
    $demoDeadline = [datetime]::UtcNow.AddSeconds(90)
    while ((Invoke-MySql $demoAdmin $pendingSql 'copper_phase2_dev') -ne '0') {
        if ([datetime]::UtcNow -gt $demoDeadline) { throw 'Demo energy backfill did not complete. Check .local/logs/backend.log and rebuild/restart an older backend.' }
        Start-Sleep -Milliseconds 500
    }
    Write-Host 'Demo energy readings are ready from 2026-01-01 through the current completed hour.'
}
if (-not (Get-OwnedProcess 'frontend')) {
    if (Test-LocalPort 5174) { throw 'Frontend port 5174 is occupied by another process.' }
    $nodePath = (Get-Command node -ErrorAction Stop).Source
    $frontendProcess = Start-Process -FilePath $nodePath -ArgumentList @(('"' + $vitePath + '"'),'--host','127.0.0.1','--port','5174','--strictPort') -WorkingDirectory (Join-Path $ProjectRoot 'frontend') -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $LocalRoot 'logs/frontend.log') -RedirectStandardError (Join-Path $LocalRoot 'logs/frontend-error.log')
    Save-OwnedProcess 'frontend' $frontendProcess $nodePath
}
Wait-Http 'http://127.0.0.1:5174/'
& "$PSScriptRoot/Check-Dev.ps1"
Write-Host 'Open http://127.0.0.1:5174/ . Use Stop-Dev.ps1 to stop only this project.'
