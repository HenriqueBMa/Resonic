# Runs the dedicated test server once, checks a few chunks, prints the biome
# census (each biome's share of the land within 12288 blocks) and stops.
#
#   powershell -ExecutionPolicy Bypass -File tools/census.ps1 [seed]
#
# Use it after changing core/terrain/WorldModel.climate or ClimateModel.
# Runs in run-selfcheck/ (see build.gradle); its test world is deleted before and after.
param([string]$seed = '')
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
$props = Join-Path $root 'run-selfcheck\server.properties'
$enc = New-Object System.Text.UTF8Encoding($false)
$orig = [IO.File]::ReadAllText($props)
try {
    if ($seed -ne '') { [IO.File]::WriteAllText($props, ($orig -replace 'level-seed=.*', "level-seed=$seed"), $enc) }
    if (Test-Path run-selfcheck\world) { Remove-Item -Recurse -Force run-selfcheck\world -Confirm:$false }
    $out = .\gradlew.bat runServer -Pselfcheck=8 -Pcensus=12288 --console=plain 2>&1 | ForEach-Object { "$_" }
    $lines = $out | Select-String -Pattern 'error:|self-check (PASSED|FAILED)|expected|Exception|\(resonic\)\s+[0-9]|biome census|land by|\(resonic\)\s+(valley|low|mid|high|peaks) ' |
        ForEach-Object { $_.Line -replace '^\[[0-9:]+\] \[Server thread/\w+\] \(resonic\) ', '' }
} finally {
    [IO.File]::WriteAllText($props, $orig, $enc)
    if (Test-Path run-selfcheck\world) { Remove-Item -Recurse -Force run-selfcheck\world -Confirm:$false }
    Pop-Location
}
# Printed only after the clean-up, so cutting the output short cannot skip it.
$lines
