param(
    [string]$BaseUri = 'http://127.0.0.1:18280',
    [string]$NonProductionDate = '2026-10-10'
)
$ErrorActionPreference = 'Stop'
# Read-only acceptance for the default development fixture; requires no database credentials.
foreach ($date in @('2026-01-01', $NonProductionDate, '2025-12-31')) {
    $response = Invoke-RestMethod -Uri "$BaseUri/api/v1/energy/totals?from=$date&to=$date" -TimeoutSec 20
    if ($response.code -ne 'OK' -or @($response.data.workshops).Count -ne 2) { throw "Unexpected demo response on $date" }
    foreach ($workshop in $response.data.workshops) {
        foreach ($kind in @('electricity','water','gas')) {
            $item = $workshop.$kind
            $missingReading = @($item.missingItems | Where-Object { $_.code -eq 'SOURCE_ROW_MISSING' }).Count -gt 0
            if ($date -eq '2025-12-31') {
                if (-not $missingReading -or $null -ne $item.value) { throw "Expected missing readings before demo start: $kind" }
            } else {
                if ($missingReading -or $item.completeness -ne 'COMPLETE' -or $null -eq $item.value) {
                    throw "Expected complete demo readings: $date / $kind"
                }
                if ($date -eq $NonProductionDate -and [decimal]$item.value -ne 0) {
                    throw "Expected zero usage on $NonProductionDate. Choose an actual non-production day with -NonProductionDate."
                }
            }
        }
    }
    Write-Host "PASS demo energy $date"
}
Write-Host 'Read-only checks passed; energy price and production confirmation reminders remain independent.'
