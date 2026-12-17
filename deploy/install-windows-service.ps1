# Makes the NAVAREA / NOTAM Visualizer start with this Windows computer, without anybody signed in, and lets the network
# reach it when services.ini says so. Run it once in a PowerShell window opened with "Run as administrator":
#
#   powershell -ExecutionPolicy Bypass -File deploy\install-windows-service.ps1            install and start
#   powershell -ExecutionPolicy Bypass -File deploy\install-windows-service.ps1 -Remove    take it away again
#
# Before it: start the application once with start.bat, so that the database and the passwords exist, and for use over
# the network set APP_HOST=0.0.0.0 and the certificate in services.ini. After a change in services.ini:
#   Stop-ScheduledTask NavareaNotamVisualizer; .\stop.bat; run this script again
#
# It is a scheduled task, run by your own account with ordinary rights: PostgreSQL refuses to run as an administrator,
# and only your account may read the passwords. No password of yours is stored.
param([switch]$Remove)
$ErrorActionPreference = 'Stop'
$name = 'NavareaNotamVisualizer'
$rule = 'NAVAREA NOTAM Visualizer'
$root = Split-Path -Parent $PSScriptRoot

$me = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $me.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'Open PowerShell with "Run as administrator" and run this again.' }

if (Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue) {
    Stop-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $name -Confirm:$false
}
Get-NetFirewallRule -DisplayName $rule -ErrorAction SilentlyContinue | Remove-NetFirewallRule
if ($Remove) {
    Write-Host 'Removed. The application, its database and its files are untouched. stop.bat stops what is still running.'
    return
}

. (Join-Path $root 'scripts\secrets.ps1')
$services = Get-NavServices $root
if (-not (Test-Path (Join-Path $root 'target\navnotam.war'))) { throw 'The application is not built yet. Run build.bat first.' }
if ($services.PostgresHere -and -not (Test-Path (Join-Path $root '.dev\pgdata\PG_VERSION'))) { throw 'Start the application once with start.bat first, which makes the database.' }

$log = Join-Path $root '.dev\service.log'
$command = "& '" + (Join-Path $root 'start.ps1').Replace("'", "''") + "' -Server *> '" + $log.Replace("'", "''") + "'"
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($command))
$action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -EncodedCommand $encoded" -WorkingDirectory $root
$trigger = New-ScheduledTaskTrigger -AtStartup
# S4U: runs whether or not this account is signed in, without keeping its password.
$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType S4U -RunLevel Limited
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -RestartCount 10 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger -Principal $principal -Settings $settings `
    -Description 'NAVAREA / NOTAM Visualizer: database, map server and application' | Out-Null

# The firewall opens only what services.ini gives a network address, and only to the local network.
$ports = @()
if ($services.APP_HOST -notin '127.0.0.1', 'localhost', '::1') { $ports += $services.APP_PORT }
if ($services.PostgresHere -and -not $services.PostgresLoopback) { $ports += $services.POSTGRES_PORT }
if ($services.GeoserverHere -and -not $services.GeoserverLoopback) { $ports += $services.GEOSERVER_PORT }
if ($ports) {
    New-NetFirewallRule -DisplayName $rule -Direction Inbound -Action Allow -Protocol TCP -LocalPort $ports -RemoteAddress LocalSubnet -Profile Domain, Private | Out-Null
    Write-Host "Firewall: port $($ports -join ', ') is open to the local network (private and domain networks)."
} else {
    Write-Host 'Only this computer can reach the application (APP_HOST in services.ini).'
}
Start-ScheduledTask -TaskName $name
Write-Host "Started, and from now on it starts with the computer. Address on this computer: $($services.AppUrl)"
Write-Host "What it writes: $log"
