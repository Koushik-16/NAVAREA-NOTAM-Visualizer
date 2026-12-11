# Starts the portable PostgreSQL and GeoServer from .dev\, on the ports in ports.ini, both reachable from
# this computer only. On first run it also creates the cluster, the navnotam role and the database.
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

# The ports come from ports.ini in the project folder.
$ports = Get-NavPorts $root
$pgPort = $ports.POSTGRES_PORT
$gsPort = $ports.GEOSERVER_PORT
$gsUrl = "http://127.0.0.1:$gsPort/geoserver"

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
        Write-Host 'This copy has its database but no passwords on this computer (it was copied or moved here).'
        Write-Host "New passwords are being set, and kept in $secretsFile"
    } else {
        Write-Host "Generated passwords in $secretsFile"
    }
}
# Ignored while the cluster still trusts local connections, and needed once it no longer does.
$env:PGPASSWORD = $secrets.postgres

# ---- PostgreSQL ----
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

# The port in ports.ini. PostgreSQL reads its port when it starts, so a running server on another port is stopped
# here and started again below.
$pgConf = Join-Path $pgData 'postgresql.conf'
$confLines = Get-Content $pgConf
$portLines = @($confLines | Where-Object { $_ -match '^\s*port\s*=\s*(\d+)' })
$configuredPort = if ($portLines) { [int]([regex]::Match($portLines[-1], '\d+').Value) } else { 5432 }
if ($configuredPort -ne $pgPort) {
    Write-Host "Moving PostgreSQL from port $configuredPort to $pgPort (ports.ini)"
    $confLines = @($confLines | Where-Object { $_ -notmatch '^\s*port\s*=' }) + "port = $pgPort"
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
    $output = $sql | & (Join-Path $pgBin 'postgres.exe') --single -D $pgData -c password_encryption=scram-sha-256 postgres 2>&1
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

# ---- GeoServer ----
# Listen on this computer only. The application is GeoServer's only client.
$startIni = Join-Path $gs 'start.ini'
if (-not (Select-String -Path $startIni -Pattern '^jetty\.http\.host=127\.0\.0\.1' -Quiet)) {
    (Get-Content $startIni) -replace '^#?\s*jetty\.http\.host=.*', 'jetty.http.host=127.0.0.1' | Set-Content $startIni -Encoding ascii
    if (-not (Select-String -Path $startIni -Pattern '^jetty\.http\.host=127\.0\.0\.1' -Quiet)) {
        Add-Content $startIni "`njetty.http.host=127.0.0.1" -Encoding ascii
    }
    # A copy already running may be listening on every network address, so it is restarted.
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -like '*geoserver*start.jar*' } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
    Start-Sleep -Seconds 2
}
# The port in ports.ini. A GeoServer running on another port is restarted on the new one.
if (-not (Select-String -Path $startIni -Pattern "^jetty\.http\.port=$gsPort\s*$" -Quiet)) {
    Write-Host "Moving GeoServer to port $gsPort (ports.ini)"
    $iniLines = @((Get-Content $startIni) | Where-Object { $_ -notmatch '^\s*jetty\.http\.port=' }) + "jetty.http.port=$gsPort"
    $iniLines | Set-Content $startIni -Encoding ascii
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
        Where-Object { $_.CommandLine -like '*geoserver*start.jar*' } |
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
        Where-Object { $_.CommandLine -like '*geoserver*start.jar*' } |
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
    # GeoServer 2.28 is made for Java 17 and 21, so it keeps the bundled Java 21 whichever Java the application uses.
    $env:JAVA_HOME = if (Test-Path (Join-Path $dev 'jdk21\bin\java.exe')) { Join-Path $dev 'jdk21' } else { Get-NavJavaHome $root }
    $env:GEOSERVER_HOME = $gs
    $env:GEOSERVER_DATA_DIR = Join-Path $gs 'data_dir'
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    $javaArgs = @(
        '-Xms256m', '-Xmx1g', (Quote ('-DGEOSERVER_DATA_DIR=' + $env:GEOSERVER_DATA_DIR)), (Quote ('-Djetty.base=' + $gs)), (Quote ('-Djetty.home=' + $gs)),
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
