# Starts the portable PostgreSQL and GeoServer from .dev\, at the addresses and ports in services.ini. A service
# whose address there is another computer's is left to that computer. With the addresses as delivered (127.0.0.1)
# both can be reached from this computer only. On first run it also creates the cluster, the navnotam role and the database.
#
# On a computer that only runs the database or GeoServer for an application elsewhere, run this script alone.
#
# Passwords: the first run generates random passwords for the PostgreSQL superuser, the application's
# database account, GeoServer's admin account and GeoServer's read-only database account. They are kept in
# secrets\passwords.json in the project folder and in %USERPROFILE%\.navnotam\secrets\ (see scripts\secrets.ps1),
# readable only by this Windows account, and start.ps1 hands them to the application. Nothing here uses a
# default password.
#
# New passwords (change-passwords.bat, or a database that arrives without any) are given to PostgreSQL in
# single-user mode (no network connection is opened while they are replaced), and to GeoServer by a one-time
# entry in its user file that it replaces with a hash at once. All of it works without a network.
#
# Run scripts\dev-setup.ps1 once beforehand. Stop everything with scripts\dev-stop.ps1.
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$dev = Join-Path $root '.dev'
$pgBin = Join-Path $dev 'pgsql\bin'
$pgData = Join-Path $dev 'pgdata'
$psql = Join-Path $pgBin 'psql.exe'
$gs = Join-Path $dev 'geoserver'

# Start-Process joins arguments without quoting them, and this path may contain spaces.
function Quote($value) { '"' + $value + '"' }

. (Join-Path $PSScriptRoot 'secrets.ps1')

# The addresses and ports come from services.ini in the project folder.
$services = Get-NavServices $root
$pgPort = $services.POSTGRES_PORT
$gsPort = $services.GEOSERVER_PORT
$gsUrl = "http://$($services.GeoserverClient):$gsPort/geoserver"

# ---- Secrets ----
$secrets = Read-NavSecrets $root
$recover = $false
# change-passwords.bat has saved new passwords and left this marker: they are given to PostgreSQL and GeoServer
# here, the same way as for a copy that arrives without its passwords. The marker goes once all have them.
$rekeyMarker = Join-Path $dev 'rekey-pending'
if ($secrets -and (Test-Path $rekeyMarker)) {
    $recover = $true
    Write-Host 'Setting the new passwords made by change-passwords'
}
if (-not $secrets) {
    $secrets = [pscustomobject]@{ postgres = (New-Secret); navnotam = (New-Secret); geoserver = (New-Secret); gis = (New-Secret) }
    $secretsFile = Save-NavSecrets $root $secrets
    if (Test-Path (Join-Path $pgData 'PG_VERSION')) {
        $recover = $true
        # If this start is interrupted, the next one finishes giving out the new passwords.
        New-Item -ItemType File -Force $rekeyMarker | Out-Null
        Write-Host 'This copy has its database but no passwords on this computer (it was copied or moved here).'
        Write-Host "New passwords are being set, and kept in $secretsFile"
    } else {
        Write-Host "Generated passwords in $secretsFile"
    }
}
# Ignored while the cluster still trusts local connections, and needed once it no longer does.
$env:PGPASSWORD = $secrets.postgres

# ---- PostgreSQL ----
if ($services.PostgresHere) {
# An upgrade of the programs that stopped half-way (for example a download that broke off) can leave PostgreSQL
# without PostGIS, and the database is unusable without it. Say so plainly rather than start a broken service.
if (-not (Test-Path (Join-Path $dev 'pgsql\share\extension\postgis.control'))) {
    throw 'PostgreSQL has no PostGIS (an upgrade did not finish). Run  powershell -ExecutionPolicy Bypass -File scripts\dev-setup.ps1  and start again.'
}
if (-not (Test-Path (Join-Path $pgData 'PG_VERSION'))) {
    Write-Host 'Creating PostgreSQL cluster'
    & (Join-Path $pgBin 'initdb.exe') -D $pgData -U postgres -A trust -E UTF8 --locale=C | Out-Null
    # Trust lasts only until the hardening below, and only this computer can connect at all.
    Add-Content (Join-Path $pgData 'postgresql.conf') "`nlisten_addresses = 'localhost'`nport = $pgPort`npassword_encryption = 'scram-sha-256'`n" -Encoding ascii
}

# The port and address in services.ini. PostgreSQL reads them when it starts, so a running server with others is
# stopped here and started again below.
$pgConf = Join-Path $pgData 'postgresql.conf'
$confLines = Get-Content $pgConf
$portLines = @($confLines | Where-Object { $_ -match '^\s*port\s*=\s*(\d+)' })
$configuredPort = if ($portLines) { [int]([regex]::Match($portLines[-1], '\d+').Value) } else { 5432 }
$listen = if ($services.PostgresLoopback) { 'localhost' } elseif ($services.POSTGRES_HOST -in '0.0.0.0', '::') { '*' } else { "localhost,$($services.POSTGRES_HOST)" }
# How many people are served decides how many connections and how much memory PostgreSQL may use.
$tuning = @{
    SMALL  = [ordered]@{ max_connections = 40; shared_buffers = "'96MB'"; work_mem = "'4MB'"; effective_cache_size = "'512MB'" }
    NORMAL = [ordered]@{ max_connections = 100; shared_buffers = "'256MB'"; work_mem = "'8MB'"; effective_cache_size = "'2GB'" }
    LARGE  = [ordered]@{ max_connections = 200; shared_buffers = "'1GB'"; work_mem = "'16MB'"; effective_cache_size = "'8GB'" }
}[$services.Size]
$wanted = [ordered]@{ listen_addresses = "'$listen'"; port = "$pgPort" }
foreach ($key in $tuning.Keys) { $wanted[$key] = "$($tuning[$key])" }
$different = @($wanted.Keys | Where-Object {
    $key = $_
    $last = $confLines | Where-Object { $_ -match "^\s*$key\s*=" } | Select-Object -Last 1
    -not $last -or ($last -replace '^[^=]*=\s*', '' -replace '\s*#.*$', '').Trim() -ne $wanted[$key]
})
if ($different) {
    if ($configuredPort -ne $pgPort) { Write-Host "Moving PostgreSQL from port $configuredPort to $pgPort (services.ini)" }
    $confLines = @($confLines | Where-Object { $line = $_; -not ($wanted.Keys | Where-Object { $line -match "^\s*$_\s*=" }) })
    $confLines += $wanted.Keys | ForEach-Object { "$_ = $($wanted[$_])" }
    $confLines | Set-Content $pgConf -Encoding ascii
    & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData status *> $null
    if ($LASTEXITCODE -eq 0) { & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData stop -m fast | Out-Null }
}

if ($recover) {
    & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData status *> $null
    if ($LASTEXITCODE -eq 0) { & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData stop -m fast | Out-Null }
    # Single-user mode reads these lines from standard input and opens no network connection at all.
    $sql = "ALTER ROLE postgres PASSWORD '$($secrets.postgres)';`n" +
        'DO $do$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ''navnotam'') THEN ' +
        "EXECUTE 'ALTER ROLE navnotam PASSWORD ''$($secrets.navnotam)'''; END IF; END " + '$do$;' + "`n"
    # After a computer was switched off without stopping it, PostgreSQL first tells how it recovers. Windows PowerShell
    # would take those lines for an error and stop here.
    $ErrorActionPreference = 'Continue'
    $output = $sql | & (Join-Path $pgBin 'postgres.exe') --single -D $pgData -c password_encryption=scram-sha-256 postgres 2>&1 | ForEach-Object { "$_" }
    $ErrorActionPreference = 'Stop'
    if ($LASTEXITCODE -ne 0 -or (($output | Out-String) -match 'ERROR')) {
        throw "Could not set new PostgreSQL passwords. Start this without 'Run as administrator'. $($output | Out-String)"
    }
    Write-Host 'Set new PostgreSQL passwords'
}

& (Join-Path $pgBin 'pg_ctl.exe') -D $pgData status *> $null
if ($LASTEXITCODE -ne 0) {
    Write-Host "Starting PostgreSQL on port $pgPort"
    # Not run inline: the server inherits this shell's handles, so a pipe here would never close.
    Start-Process -FilePath (Join-Path $pgBin 'pg_ctl.exe') -WindowStyle Hidden `
        -ArgumentList @('-D', (Quote $pgData), '-l', (Quote (Join-Path $dev 'postgres.log')), 'start')
    for ($i = 0; $i -lt 60; $i++) {
        & (Join-Path $pgBin 'pg_isready.exe') -h localhost -p $pgPort *> $null
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Milliseconds 500
    }
    if ($LASTEXITCODE -ne 0) { throw "PostgreSQL did not start. See $dev\postgres.log" }
}

$exists = & $psql -h localhost -p $pgPort -U postgres -tAc "SELECT 1 FROM pg_database WHERE datname = 'navnotam'"
if ($exists -ne '1') {
    Write-Host 'Creating database'
    & $psql -h localhost -p $pgPort -U postgres -c "CREATE ROLE navnotam LOGIN PASSWORD '$($secrets.navnotam)'" | Out-Null
    & $psql -h localhost -p $pgPort -U postgres -c 'CREATE DATABASE navnotam OWNER navnotam' | Out-Null
    # CREATE EXTENSION needs a superuser. On a shared server, ask the DBA to run these two lines.
    & $psql -h localhost -p $pgPort -U postgres -d navnotam -c 'CREATE EXTENSION postgis; CREATE EXTENSION pg_trgm;' | Out-Null
}

# Replaces password-free local access with SCRAM passwords, once.
$hba = Join-Path $pgData 'pg_hba.conf'
if (Select-String -Path $hba -Pattern '^\s*(local|host)\s.*\strust\s*$' -Quiet) {
    Write-Host 'Requiring passwords for PostgreSQL'
    & $psql -h localhost -p $pgPort -U postgres -c "SET password_encryption = 'scram-sha-256'; ALTER ROLE postgres PASSWORD '$($secrets.postgres)'; ALTER ROLE navnotam PASSWORD '$($secrets.navnotam)';" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not set the PostgreSQL passwords.' }
    (Get-Content $hba) -replace '\strust\s*$', ' scram-sha-256' | Set-Content $hba -Encoding ascii
    & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData reload | Out-Null
    Restrict-ToMe $hba
}

# Other computers on the same network may sign in to this one database, with a password, only when services.ini gives
# PostgreSQL a network address. Never as the superuser.
$networkRule = '# navnotam: from services.ini'
$hbaLines = @(Get-Content $hba)
$withoutRule = @($hbaLines | Where-Object { $_ -notlike "*$networkRule" })
$wantedLines = if ($services.PostgresLoopback) { $withoutRule } else { $withoutRule + "host $($services.POSTGRES_DATABASE) navnotam,navnotam_gis samenet scram-sha-256 $networkRule" }
if (($hbaLines -join "`n") -ne ($wantedLines -join "`n")) {
    $wantedLines | Set-Content $hba -Encoding ascii
    & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData reload | Out-Null
    Restrict-ToMe $hba
}

# GeoServer's own database account: it can sign in and read, and nothing more. The application grants it the one
# view GeoServer publishes. Only this account and the application's own may connect to the database at all.
if (-not $secrets.gis) {
    $secrets | Add-Member -NotePropertyName gis -NotePropertyValue (New-Secret)
    Save-NavSecrets $root $secrets | Out-Null
}
$roleSql = 'DO $do$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = ''navnotam_gis'') THEN ' +
    'CREATE ROLE navnotam_gis LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS; END IF; END $do$; ' +
    "ALTER ROLE navnotam_gis PASSWORD '$($secrets.gis)'; " +
    'ALTER ROLE navnotam_gis SET default_transaction_read_only = on; ' +
    'REVOKE ALL ON DATABASE navnotam FROM PUBLIC; GRANT CONNECT ON DATABASE navnotam TO navnotam, navnotam_gis;'
& $psql -h localhost -p $pgPort -U postgres -d navnotam -v ON_ERROR_STOP=1 -c $roleSql | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Could not set up GeoServer's read-only database account." }
Write-Host "PostgreSQL is ready (port $pgPort)."
} else {
    Write-Host "Using the database at $($services.POSTGRES_HOST):$pgPort (services.ini)"
}

if (-not $services.GeoserverHere) {
    if ($services.UseGeoserver) { Write-Host "Using the GeoServer at $($services.GEOSERVER_HOST):$gsPort (services.ini)" } else { Write-Host 'GeoServer is switched off (services.ini).' }
    if ((Test-Path $rekeyMarker) -and $services.PostgresHere) {
        Remove-Item $rekeyMarker -Force
        Write-Host 'The database passwords have been changed.'
    }
    return
}

# ---- GeoServer ----
# As delivered it listens on this computer only: the application is GeoServer's only client.
$startIni = Join-Path $gs 'start.ini'
$gsHost = if ($services.GeoserverLoopback) { '127.0.0.1' } else { $services.GEOSERVER_HOST }
if (-not (Select-String -Path $startIni -Pattern ('^jetty\.http\.host=' + [regex]::Escape($gsHost) + '\s*$') -Quiet)) {
    $iniLines = @((Get-Content $startIni) | Where-Object { $_ -notmatch '^#?\s*jetty\.http\.host=' }) + "jetty.http.host=$gsHost"
    $iniLines | Set-Content $startIni -Encoding ascii
    # A copy already running may be listening on another address, so it is restarted.
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf((Join-Path $gs 'start.jar'), [StringComparison]::OrdinalIgnoreCase) -ge 0 } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
    Start-Sleep -Seconds 2
}
# The port in services.ini. A GeoServer running on another port is restarted on the new one.
if (-not (Select-String -Path $startIni -Pattern "^jetty\.http\.port=$gsPort\s*$" -Quiet)) {
    Write-Host "Moving GeoServer to port $gsPort (services.ini)"
    $iniLines = @((Get-Content $startIni) | Where-Object { $_ -notmatch '^\s*jetty\.http\.port=' }) + "jetty.http.port=$gsPort"
    $iniLines | Set-Content $startIni -Encoding ascii
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf((Join-Path $gs 'start.jar'), [StringComparison]::OrdinalIgnoreCase) -ge 0 } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
    Start-Sleep -Seconds 2
}

# New passwords for GeoServer (a copy that arrived without them, or change-passwords): its admin gets the new one
# through a one-time plain-text entry in its user file, which is replaced by a hash as soon as GeoServer has started
# (below). GeoServer is stopped for this. An entry left by an interrupted run is finished the same way.
$gsUsers = Join-Path $gs 'data_dir\security\usergroup\default\users.xml'
$gsRekey = (Test-Path $gsUsers) -and ((Get-Content $gsUsers -Raw) -match 'password="plain:')
if ($recover -and (Test-Path $gsUsers)) {
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -and $_.CommandLine.IndexOf((Join-Path $gs 'start.jar'), [StringComparison]::OrdinalIgnoreCase) -ge 0 } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
    Start-Sleep -Seconds 2
    [xml]$users = Get-Content $gsUsers -Raw
    $admin = $users.userRegistry.users.user | Where-Object { $_.name -eq 'admin' }
    if ($admin) {
        $admin.SetAttribute('password', 'plain:' + $secrets.geoserver)
        $users.Save($gsUsers)
        $gsRekey = $true
    }
}

$geoserverUp = $false
try {
    Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 "$gsUrl/web/" | Out-Null
    $geoserverUp = $true
} catch { }
if (-not $geoserverUp) {
    Write-Host "Starting GeoServer on port $gsPort (takes about 30 seconds)"
    # The JDK installed on this computer, the same one the application runs on.
    $env:JAVA_HOME = Get-NavJavaHome $root
    $env:GEOSERVER_HOME = $gs
    $env:GEOSERVER_DATA_DIR = Join-Path $gs 'data_dir'
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    $javaArgs = @(
        '-Xms256m', "-Xmx$($services.GeoserverMemory)", (Quote ('-DGEOSERVER_DATA_DIR=' + $env:GEOSERVER_DATA_DIR)), (Quote ('-Djetty.base=' + $gs)), (Quote ('-Djetty.home=' + $gs)),
        '--add-exports=java.desktop/sun.awt.image=ALL-UNNAMED', '--add-opens=java.base/java.lang=ALL-UNNAMED',
        '--add-opens=java.base/java.util=ALL-UNNAMED', '--add-opens=java.base/java.lang.reflect=ALL-UNNAMED',
        '--add-opens=java.base/java.text=ALL-UNNAMED', '--add-opens=java.desktop/java.awt.font=ALL-UNNAMED',
        '--add-opens=java.desktop/sun.awt.image=ALL-UNNAMED', '--add-opens=java.naming/com.sun.jndi.ldap=ALL-UNNAMED',
        '--add-opens=java.desktop/sun.java2d.pipe=ALL-UNNAMED', '-jar', (Quote (Join-Path $gs 'start.jar'))
    )
    Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $gs -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $dev 'geoserver.log') -RedirectStandardError (Join-Path $dev 'geoserver.err.log')
}

# Replaces GeoServer's well-known default admin and master passwords, once.
function Test-GeoServerLogin($password) {
    $pair = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("admin:$password"))
    try {
        Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 -Headers @{ Authorization = "Basic $pair" } "$gsUrl/rest/about/version.json" | Out-Null
        return $true
    } catch { return $false }
}
$ready = $false
for ($i = 0; $i -lt 120; $i++) {
    try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 "$gsUrl/web/" | Out-Null; $ready = $true; break } catch { Start-Sleep -Seconds 1 }
}
if ($ready -and $gsRekey) {
    for ($i = 0; $i -lt 30 -and -not (Test-GeoServerLogin $secrets.geoserver); $i++) { Start-Sleep -Seconds 1 }
    if (-not (Test-GeoServerLogin $secrets.geoserver)) { throw 'GeoServer did not accept its new password. See .dev\geoserver.log' }
    # Set again through GeoServer, so it is kept as a hash instead of the one-time plain entry.
    $headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("admin:$($secrets.geoserver)")) }
    Invoke-WebRequest -UseBasicParsing -Method Put -Headers $headers -ContentType 'application/json' `
        -Body (@{ newPassword = $secrets.geoserver } | ConvertTo-Json) "$gsUrl/rest/security/self/password" | Out-Null
    for ($i = 0; $i -lt 15 -and ((Get-Content $gsUsers -Raw) -match 'password="plain:'); $i++) { Start-Sleep -Seconds 1 }
    if ((Get-Content $gsUsers -Raw) -match 'password="plain:') { Write-Host 'Warning: GeoServer still keeps its admin password as plain text.' }
    Write-Host 'Set a new GeoServer password'
} elseif ($ready -and (Test-GeoServerLogin 'geoserver')) {
    Write-Host 'Replacing GeoServer default passwords'
    $headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:geoserver')) }
    Invoke-WebRequest -UseBasicParsing -Method Put -Headers $headers -ContentType 'application/json' `
        -Body (@{ newPassword = $secrets.geoserver } | ConvertTo-Json) "$gsUrl/rest/security/self/password" | Out-Null
    # GeoServer reloads its users a moment after the change, so wait until the new password is in force.
    for ($i = 0; $i -lt 30 -and -not (Test-GeoServerLogin $secrets.geoserver); $i++) { Start-Sleep -Seconds 1 }
    $headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("admin:$($secrets.geoserver)")) }
    try {
        Invoke-WebRequest -UseBasicParsing -Method Put -Headers $headers -ContentType 'application/json' `
            -Body (@{ oldMasterPassword = 'geoserver'; newMasterPassword = $secrets.geoserver } | ConvertTo-Json) "$gsUrl/rest/security/masterpw.json" | Out-Null
        New-Item -ItemType File -Force (Join-Path $dev 'geoserver-master-changed') | Out-Null
    } catch {
        Write-Host "GeoServer's master password was not changed: $($_.Exception.Message)"
    }
    if (Test-GeoServerLogin 'geoserver') { throw 'GeoServer still accepts its default password.' }
} elseif ($ready -and (Test-GeoServerLogin $secrets.geoserver) -and -not (Test-Path (Join-Path $dev 'geoserver-master-changed'))) {
    # Finishes a run that changed the admin password but stopped before the master password.
    $headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("admin:$($secrets.geoserver)")) }
    try {
        Invoke-WebRequest -UseBasicParsing -Method Put -Headers $headers -ContentType 'application/json' `
            -Body (@{ oldMasterPassword = 'geoserver'; newMasterPassword = $secrets.geoserver } | ConvertTo-Json) "$gsUrl/rest/security/masterpw.json" | Out-Null
        New-Item -ItemType File -Force (Join-Path $dev 'geoserver-master-changed') | Out-Null
        Write-Host "Replaced GeoServer's default master password"
    } catch {
        Write-Host "GeoServer's master password was not changed: $($_.Exception.Message)"
    }
} elseif (-not $ready) {
    Write-Host 'GeoServer is still starting. Run this script again to check its passwords.'
}

# change-passwords is finished once PostgreSQL has the new passwords (above) and GeoServer holds its new one as a hash.
if ((Test-Path $rekeyMarker) -and $ready -and -not ((Test-Path $gsUsers) -and ((Get-Content $gsUsers -Raw) -match 'password="plain:'))) {
    Remove-Item $rekeyMarker -Force
    Write-Host 'All passwords have been changed.'
}

Write-Host "PostgreSQL (port $pgPort) and GeoServer (port $gsPort) are ready."
