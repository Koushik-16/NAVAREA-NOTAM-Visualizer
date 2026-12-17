# Stops the application and the portable PostgreSQL and GeoServer. Data is kept.
$root = Split-Path -Parent $PSScriptRoot
$dev = Join-Path $root '.dev'

Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
    Where-Object { $_.CommandLine -and (($_.CommandLine.IndexOf((Join-Path $root 'target\navnotam.war'), [StringComparison]::OrdinalIgnoreCase) -ge 0) -or ($_.CommandLine.IndexOf((Join-Path $dev 'geoserver\start.jar'), [StringComparison]::OrdinalIgnoreCase) -ge 0)) } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }

# Nothing to stop when the database is on another computer (services.ini).
if (Test-Path (Join-Path $dev 'pgdata\postmaster.pid')) {
    & (Join-Path $dev 'pgsql\bin\pg_ctl.exe') -D (Join-Path $dev 'pgdata') -m fast stop
}
