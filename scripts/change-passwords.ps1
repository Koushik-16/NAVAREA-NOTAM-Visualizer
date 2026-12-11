# Replaces every password of this installation with new random ones, without a network connection:
#   - PostgreSQL's superuser (postgres),
#   - the application's database account (navnotam),
#   - GeoServer's read-only database account (navnotam_gis),
#   - GeoServer's administrator (admin),
# and, with -ResetAdmin <account>, gives that application account a one-time password at the next start.
#
#   change-passwords.bat                       (asks whether to reset an application account too)
#   powershell -ExecutionPolicy Bypass -File scripts\change-passwords.ps1 [-ResetAdmin admin] [-Show]
#
# The application, PostgreSQL and GeoServer are stopped, the new passwords are saved in both copies
# (secrets\passwords.json and %USERPROFILE%\.navnotam\secrets\), and PostgreSQL and GeoServer are started with
# them. If anything stops half-way, the next start.bat finishes the change: the saved passwords are always the
# ones being put in place. Start the application again with start.bat afterwards.
param(
    [string]$ResetAdmin,
    # Also prints the new passwords in this window. They are in secrets\passwords.json either way.
    [switch]$Show
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$dev = Join-Path $root '.dev'
. (Join-Path $PSScriptRoot 'secrets.ps1')

if ($ResetAdmin -and $ResetAdmin -notmatch '^[a-z0-9][a-z0-9._-]{2,31}$') {
    throw 'The account name must be 3 to 32 small letters, digits, dots, dashes or underscores.'
}
if (-not (Test-Path (Join-Path $dev 'pgdata\PG_VERSION'))) {
    throw 'There is no database here yet. Start the application once with start.bat first.'
}
$old = Read-NavSecrets $root
if (-not $old) { throw 'This installation has no passwords yet. Start it once with start.bat first.' }

# 1. Everything stops: the start.bat window (so it does not restart the application with the old passwords),
#    the application, GeoServer and PostgreSQL.
Write-Host 'Stopping the application, GeoServer and PostgreSQL...'
Get-CimInstance Win32_Process -Filter "Name = 'powershell.exe'" |
    Where-Object { $_.CommandLine -like '*start.ps1*' -and $_.ProcessId -ne $PID } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
    Where-Object { $_.CommandLine -like '*navnotam.war*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
& (Join-Path $PSScriptRoot 'dev-stop.ps1') | Out-Null

# 2. New passwords, saved before anything is changed, with the marker that tells dev-start.ps1 to put them in place.
$new = [pscustomobject]@{ postgres = (New-Secret); navnotam = (New-Secret); geoserver = (New-Secret); gis = (New-Secret) }
$file = Save-NavSecrets $root $new
New-Item -ItemType File -Force (Join-Path $dev 'rekey-pending') | Out-Null
Write-Host "New passwords saved in $file and in $(Get-NavSecretsFile $root)"

# 3. PostgreSQL and GeoServer take them (offline: PostgreSQL in single-user mode, GeoServer through its user file).
& (Join-Path $PSScriptRoot 'dev-start.ps1')
if (Test-Path (Join-Path $dev 'rekey-pending')) {
    throw 'The change is not finished (GeoServer was still starting). Run start.bat: it finishes the change first.'
}

# 4. An application account to get a one-time password: start.ps1 passes it on at the next start.
if ($ResetAdmin) {
    Set-Content (Join-Path $dev 'reset-admin') $ResetAdmin -Encoding ascii
    Write-Host "At the next start, the application account '$ResetAdmin' gets a one-time password, shown in the start.bat window."
}

if ($Show) {
    Write-Host ''
    Write-Host "  postgres      $($new.postgres)"
    Write-Host "  navnotam      $($new.navnotam)"
    Write-Host "  navnotam_gis  $($new.gis)"
    Write-Host "  GeoServer     admin / $($new.geoserver)"
}
Write-Host ''
Write-Host 'All passwords have been changed. Start the application again with start.bat.'
