# Starts PostgreSQL, GeoServer and the application, then opens the browser.
# Press Ctrl+C to stop the application. scripts\dev-stop.ps1 also stops PostgreSQL and GeoServer.
#   powershell -ExecutionPolicy Bypass -File start.ps1
# On a server, without a browser window (deploy\install-windows-service.ps1 makes it start with the computer):
#   powershell -ExecutionPolicy Bypass -File start.ps1 -Server
param([switch]$Server)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$war = Join-Path $root 'target\navnotam.war'
. (Join-Path $root 'scripts\secrets.ps1')
# The JDK installed on this computer (17 or newer): NAVNOTAM_JAVA_HOME, JAVA_HOME or java on the PATH.
$javaHome = Get-NavJavaHome $root
$java = Join-Path $javaHome 'bin\java.exe'
# The addresses and ports come from services.ini in this folder.
$services = Get-NavServices $root
$url = $services.AppUrl

if (-not (Test-Path $war)) {
    & (Join-Path $root 'build.ps1') -SkipTests
}

# Only one copy can use the port, so a copy of this folder's application left running is replaced.
Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
    Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf($war, [StringComparison]::OrdinalIgnoreCase) -ge 0 } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
Start-Sleep -Milliseconds 500

# Checks that turn the usual first-start problems on a new computer into a plain message.
# Reading the passwords here (scripts\secrets.ps1) restores a missing copy, and stops with a plain message if
# they cannot be read.
Read-NavSecrets $root | Out-Null
$portsHere = @($services.APP_PORT)
if ($services.PostgresHere) { $portsHere += $services.POSTGRES_PORT }
if ($services.GeoserverHere) { $portsHere += $services.GEOSERVER_PORT }
foreach ($port in $portsHere) {
    $listener = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($listener) {
        $process = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
        # PostgreSQL or GeoServer already running from this folder is fine; anything else is in the way. GeoServer
        # runs on the computer's own Java, so for it the folder shows in its command line rather than its program path.
        $commandLine = (Get-CimInstance Win32_Process -Filter "ProcessId = $($listener.OwningProcess)" -ErrorAction SilentlyContinue).CommandLine
        $ours = ($process -and $process.Path -and $process.Path.StartsWith($root, [StringComparison]::OrdinalIgnoreCase)) -or
            ($commandLine -and $commandLine.IndexOf((Join-Path $root '.dev'), [StringComparison]::OrdinalIgnoreCase) -ge 0)
        if (-not $ours) {
            $name = if ($process) { "$($process.ProcessName) ($($process.Path))" } else { "process $($listener.OwningProcess)" }
            throw "Port $port is in use by $name. Close that program (only one copy of this application can run at a time), or choose another port in services.ini, and start again."
        }
    }
}

& (Join-Path $root 'scripts\dev-start.ps1')

# A value left over in this window would otherwise add the project folder's other maps to the server.
Remove-Item Env:MAPS_DIR -ErrorAction SilentlyContinue

# The database and GeoServer passwords that dev-start.ps1 generated. They reach the application through
# its environment only, never through a file it serves or a command line other users could list.
$secrets = Read-NavSecrets $root
if (-not $secrets) { throw 'The passwords were not created. See the messages above from starting PostgreSQL and GeoServer.' }
if (-not $env:DB_PASSWORD) { $env:DB_PASSWORD = $secrets.navnotam }
if (-not $env:GEOSERVER_PASSWORD) { $env:GEOSERVER_PASSWORD = $secrets.geoserver }
# GeoServer reads the database through its own read-only account (created by dev-start.ps1).
if ($secrets.gis -and -not $env:GEOSERVER_DB_PASSWORD) {
    $env:GEOSERVER_DB_USER = 'navnotam_gis'
    $env:GEOSERVER_DB_PASSWORD = $secrets.gis
}
$firstLogin = Join-Path $env:USERPROFILE '.navnotam\initial-admin-password.txt'

Write-Host 'Starting the application...'
# Map files and kept originals are found relative to the project folder, wherever this script is run from.
$env:APP_HOME = $root
# The application reads services.ini itself. Values left over in this window would win over it.
foreach ($name in 'SERVER_PORT', 'SERVER_ADDRESS', 'DB_URL', 'DB_USER', 'GEOSERVER_URL', 'GEOSERVER_DB_HOST', 'GEOSERVER_DB_PORT') {
    Remove-Item "Env:$name" -ErrorAction SilentlyContinue
}
$javaArgs = @('-Xms128m', "-Xmx$($services.AppMemory)") + $services.JavaOptions + @('-jar', ('"' + $war + '"'))
Write-Host "  size $($services.Size): up to $($services.AppMemory) of memory"
# change-passwords.bat -ResetAdmin: that application account gets a one-time password on this start, once.
$resetAdmin = Join-Path $root '.dev\reset-admin'
if (Test-Path $resetAdmin) {
    $env:RESET_ADMIN = (Get-Content $resetAdmin -Raw).Trim()
    Remove-Item $resetAdmin -Force
}
$app = Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $root -NoNewWindow -PassThru
# This window only asks the application on this computer whether it is up, so a certificate of one's own is fine here.
if ($services.AppSecure) {
    Add-Type -TypeDefinition 'public static class NavTrust { public static void Local() { System.Net.ServicePointManager.ServerCertificateValidationCallback = (a, b, c, d) => true; } }'
    [NavTrust]::Local()
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
}
try {
    # GeoServer can take about a minute, and the page picks how to draw warnings when it opens.
    $ready = $false
    for ($i = 0; $i -lt 60 -and -not $app.HasExited; $i++) {
        try {
            $health = Invoke-RestMethod -TimeoutSec 2 ($url + 'api/health')
            if ($health.layerReady -or ($health.status -eq 'UP' -and -not $services.UseGeoserver)) { $ready = $true; break }
        } catch { }
        Start-Sleep -Seconds 2
    }
    if ($app.HasExited) { throw 'The application stopped while starting. See the messages above.' }
    if (-not $ready) { Write-Host 'GeoServer is not ready yet, so warnings are drawn directly for now.' }

    Write-Host ''
    Write-Host "Running at $url  (Ctrl+C to stop)"
    if (Test-Path $firstLogin) {
        # Shown only in this window, on this computer. The file goes away once the password is replaced.
        Write-Host ''
        Get-Content $firstLogin | ForEach-Object { Write-Host "  $_" }
        Write-Host ''
    }
    # A web page cannot choose the graphics chip on Windows, so the browser is started on the strongest one.
    # Its own profile makes it a separate process, because a browser that is already open would ignore the flags.
    # Chrome comes first, then Edge, then whatever browser Windows opens by default.
    $browsers = @(
        "$env:ProgramFiles\Google\Chrome\Application\chrome.exe",
        "${env:ProgramFiles(x86)}\Google\Chrome\Application\chrome.exe",
        "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe",
        "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe"
    )
    $opened = [bool]$Server
    foreach ($browser in $browsers) {
        if ($opened -or -not (Test-Path $browser)) { continue }
        $profileDir = Join-Path $root ('.dev\browser-' + [IO.Path]::GetFileNameWithoutExtension($browser))
        try {
            Start-Process $browser -ArgumentList @("--app=$url", '--force_high_performance_gpu', '--ignore-gpu-blocklist', '--no-first-run', ('"--user-data-dir=' + $profileDir + '"'))
            $opened = $true
        } catch {
            Write-Host "Could not open $browser, trying the next browser."
        }
    }
    if (-not $opened) { Start-Process $url }
    # If the application stops by itself (not by Ctrl+C, which ends this script too), it is started again,
    # up to 5 times, so a crash does not leave the service down. Sessions are in the database, so nobody is
    # signed out by the restart.
    $restarts = 0
    while ($true) {
        $began = Get-Date
        $app.WaitForExit()
        # One that had run for an hour is not failing over and over.
        if ((Get-Date) - $began -gt [TimeSpan]::FromHours(1)) { $restarts = 0 }
        if ($app.ExitCode -eq 0 -or $restarts -ge 5) { break }
        $restarts++
        Write-Host "The application stopped unexpectedly (exit code $($app.ExitCode)). Restarting in 5 seconds, attempt $restarts of 5."
        Start-Sleep -Seconds 5
        $app = Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $root -NoNewWindow -PassThru
    }
} finally {
    if (-not $app.HasExited) { Stop-Process -Id $app.Id -Force -Confirm:$false }
}
