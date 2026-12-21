# Moves Resonic to a new version, publishing the one it leaves on GitHub.
#
#   .\tools\new-version.ps1 26.10
#
# 1. Builds the mod; stops if the build fails.
# 2. Commits everything (as .gitignore allows) as "Resonic <old version>", tags it v<old version>,
#    and pushes the commit and the tag to GitHub (public).
# 3. Sets mod_version in gradle.properties to the new version and starts its changelog,
#    changelogs/CHANGELOG_<new version>.md. These stay local until the next run publishes them.
#
# The first run turns the folder into a git repository with the GitHub repository as its origin
# (create the empty repository on github.com first; -Remote if it is not the default below).

param(
    [Parameter(Mandatory = $true)][string]$Next,
    [string]$Remote = 'https://github.com/HenriqueBMa/Resonic.git'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not (Get-Command git -ErrorAction SilentlyContinue) -and (Test-Path 'C:\Program Files\Git\cmd\git.exe')) {
    $env:Path = 'C:\Program Files\Git\cmd;' + $env:Path      # installed after this shell started
}
if (-not (Get-Command git -ErrorAction SilentlyContinue)) { throw 'Git is not installed (or not on PATH). Install Git for Windows first.' }

$props = Join-Path $root 'gradle.properties'
$text = [IO.File]::ReadAllText($props)
if ($text -notmatch '(?m)^mod_version=(.+?)\s*$') { throw 'mod_version not found in gradle.properties' }
$current = $Matches[1]
if ($Next -eq $current) { throw "Already at $current" }

Write-Host "Building $current ..."
cmd /c '.\gradlew.bat build -q -x test'
if ($LASTEXITCODE -ne 0) { throw 'Build failed: nothing was published.' }

if (-not (Test-Path (Join-Path $root '.git'))) {
    git init -b main
    git remote add origin $Remote
}

git add -A
git diff --cached --quiet
if ($LASTEXITCODE -ne 0) { git commit -m "Resonic $current" }
git rev-parse -q --verify "refs/tags/v$current" | Out-Null
if ($LASTEXITCODE -ne 0) { git tag "v$current" }

Write-Host "Publishing $current to $Remote ..."
git push -u origin main
if ($LASTEXITCODE -ne 0) { throw 'Push failed: the version was not changed.' }
git push origin "v$current"
if ($LASTEXITCODE -ne 0) { throw 'Pushing the tag failed: the version was not changed.' }

$utf8 = New-Object Text.UTF8Encoding($false)
[IO.File]::WriteAllText($props, ($text -replace '(?m)^mod_version=.*$', "mod_version=$Next"), $utf8)
$log = Join-Path $root "changelogs\CHANGELOG_$Next.md"
if (-not (Test-Path $log)) {
    [IO.File]::WriteAllText($log, "# :earth_americas:  Resonic Changelog $Next`n`nRELEVANT:`n`nIRRELEVANT:`n", $utf8)
}
Write-Host "Published $current (tag v$current). Now at $Next."
