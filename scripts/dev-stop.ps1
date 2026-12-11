# Stops the application and the portable PostgreSQL and GeoServer. Data is kept.
$root = Split-Path -Parent $PSScriptRoot
$dev = Join-Path $root '.dev'

Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
    Where-Object { $_.CommandLine -like '*navnotam.war*' -or ($_.CommandLine -like '*start.jar*' -and $_.CommandLine -like "*$dev*") } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }

& (Join-Path $dev 'pgsql\bin\pg_ctl.exe') -D (Join-Path $dev 'pgdata') -m fast stop
