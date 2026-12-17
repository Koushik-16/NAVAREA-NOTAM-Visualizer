# Downloads the portable stack into .dev\ (no installers, services or registry changes), and brings an existing
# one up to the versions below:
#   Maven, PostgreSQL + PostGIS, GeoServer; and, when missing, CesiumJS (3D globe), the OCR language data and the
#   ETOPO1 terrain (maps\terrain).
# Java is not bundled: the application, Maven and GeoServer use the JDK installed on the computer (17 or newer).
#
#   powershell -ExecutionPolicy Bypass -File scripts\dev-setup.ps1            install or upgrade everything
#   powershell -ExecutionPolicy Bypass -File scripts\dev-setup.ps1 -NoTerrain without the terrain download
#
# Upgrades keep the data: the PostgreSQL cluster (.dev\pgdata) and GeoServer's data folder stay as they are. A new
# PostgreSQL patch release only replaces the programs; a new PostGIS release is applied to the database with
# ALTER EXTENSION. A different PostgreSQL major version (for example 18) needs pg_upgrade and is refused here.
# The application, PostgreSQL and GeoServer are stopped while their programs are replaced.
param([switch]$NoTerrain)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$root = Split-Path -Parent $PSScriptRoot
$dev = Join-Path $root '.dev'
$dl = Join-Path $dev 'downloads'
New-Item -ItemType Directory -Force $dl | Out-Null
. (Join-Path $PSScriptRoot 'secrets.ps1')
$ports = Get-NavServices $root

# The versions this project is tested with. Check https://www.postgresql.org/support/security/,
# https://geoserver.org/release/stable/ and https://postgis.net/ for newer patch releases.
$PostgresVersion = '17.12'
$PostgresBuild = '17.12-3'
# PostGIS 3.6.2 is built for PostgreSQL 17 and runs with every 17.x patch release. (3.7.0 was not downloadable
# from download.osgeo.org when this was set; change this line to move to it.)
$PostgisVersion = '3.6.2'
$GeoServerVersion = '2.28.6'
$MavenVersion = '3.9.16'

$urls = @{
    maven     = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$MavenVersion/apache-maven-$MavenVersion-bin.zip"
    pgsql     = "https://get.enterprisedb.com/postgresql/postgresql-$PostgresBuild-windows-x64-binaries.zip"
    postgis   = "https://download.osgeo.org/postgis/windows/pg17/postgis-bundle-pg17-${PostgisVersion}x64.zip"
    geoserver = "https://sourceforge.net/projects/geoserver/files/GeoServer/$GeoServerVersion/geoserver-$GeoServerVersion-bin.zip/download"
}

function Get-Download($name) {
    $zip = Join-Path $dl "$name.zip"
    if (-not (Test-Path $zip)) {
        Write-Host "[download] $name"
        # A connection that breaks off is retried, and each attempt carries on from where the last one stopped.
        for ($attempt = 1; $attempt -le 6; $attempt++) {
            & curl.exe -fsSL --retry 5 --retry-all-errors --retry-delay 3 -C - -o "$zip.part" $urls[$name]
            if ($LASTEXITCODE -eq 0) { break }
            Write-Host "  download interrupted (curl $LASTEXITCODE), continuing ($attempt of 6)"
            Start-Sleep -Seconds 5
        }
        if ($LASTEXITCODE -ne 0) { throw "Download failed: $($urls[$name])" }
        Move-Item "$zip.part" $zip -Force
    }
    return $zip
}

function Expand-Single($zip, $target) {
    # Unpack to a temp folder, then flatten a single top-level directory if the archive has one.
    $tmp = Join-Path $dev ('_x_' + [IO.Path]::GetRandomFileName())
    Expand-Archive -LiteralPath $zip -DestinationPath $tmp -Force
    $items = @(Get-ChildItem $tmp)
    $src = if ($items.Count -eq 1 -and $items[0].PSIsContainer) { $items[0].FullName } else { $tmp }
    New-Item -ItemType Directory -Force $target | Out-Null
    Copy-Item (Join-Path $src '*') $target -Recurse -Force
    Remove-Item $tmp -Recurse -Force
}

# Freshly unpacked files are often still being scanned by antivirus or indexed, which briefly blocks renaming
# their folder. Tried again for up to a minute.
function Rename-WithRetry($path, $newName) {
    for ($i = 1; ; $i++) {
        try {
            Rename-Item $path $newName -ErrorAction Stop
            return
        } catch {
            if ($i -ge 30) { throw }
            Start-Sleep -Seconds 2
        }
    }
}

function Stop-JavaLike($pattern) {
    Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" | Where-Object { $_.CommandLine -like $pattern } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -Confirm:$false }
}

function Installed-PostgresVersion {
    $exe = Join-Path $dev 'pgsql\bin\postgres.exe'
    if (-not (Test-Path $exe)) { return $null }
    $text = & $exe --version
    if ($text -match '(\d+\.\d+)') { return $Matches[1] }
    return '?'
}

function Installed-PostgisVersion {
    $control = Join-Path $dev 'pgsql\share\extension\postgis.control'
    if (-not (Test-Path $control)) { return $null }
    $line = Select-String -Path $control -Pattern "default_version\s*=\s*'([^']+)'" | Select-Object -First 1
    if ($line) { return $line.Matches.Groups[1].Value }
    return '?'
}

function Installed-GeoServerVersion {
    $jar = Get-ChildItem (Join-Path $dev 'geoserver\webapps\geoserver\WEB-INF\lib') -Filter 'gs-main-*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jar -and $jar.Name -match 'gs-main-(.+)\.jar') { return $Matches[1] }
    return $null
}

# ---- Java (installed on the computer) and Maven ----
Write-Host "[ok] Java: $(Get-NavJavaHome $root)"
if (Test-Path (Join-Path $dev 'maven\bin\mvn.cmd')) {
    Write-Host '[ok] maven'
} else {
    Write-Host '[unpack] maven'
    Expand-Single (Get-Download 'maven') (Join-Path $dev 'maven')
}

# ---- PostgreSQL ----
$pgBin = Join-Path $dev 'pgsql\bin'
$pgData = Join-Path $dev 'pgdata'
$pgWas = Installed-PostgresVersion
if ($pgWas -ne $PostgresVersion) {
    if ($pgWas -and $pgWas.Split('.')[0] -ne $PostgresVersion.Split('.')[0] -and (Test-Path (Join-Path $pgData 'PG_VERSION'))) {
        throw "The database was made by PostgreSQL $pgWas. Moving to $PostgresVersion needs pg_upgrade, which this script does not do."
    }
    Write-Host "[install] PostgreSQL $PostgresVersion$(if ($pgWas) { " (was $pgWas)" })"
    $zip = Get-Download 'pgsql'
    Stop-JavaLike '*navnotam.war*'
    if (Test-Path (Join-Path $pgBin 'pg_ctl.exe')) {
        & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData status *> $null
        if ($LASTEXITCODE -eq 0) { & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData stop -m fast | Out-Null }
    }
    $fresh = Join-Path $dev 'pgsql.new'
    if (Test-Path $fresh) { Remove-Item $fresh -Recurse -Force }
    Expand-Single $zip $fresh
    $old = Join-Path $dev 'pgsql'
    $previous = Join-Path $dev 'pgsql.old'
    # The Microsoft C++ runtime that the PostgreSQL programs need, kept next to them (see HOW-TO-RUN.txt), from the
    # programs being replaced, or from those an interrupted earlier run already moved aside.
    foreach ($source in @($old, $previous)) {
        if (-not (Test-Path (Join-Path $source 'bin'))) { continue }
        Get-ChildItem (Join-Path $source 'bin') -Filter '*140*.dll' | ForEach-Object {
            $target = Join-Path $fresh ('bin\' + $_.Name)
            if (-not (Test-Path $target)) { Copy-Item $_.FullName $target }
        }
    }
    if (Test-Path $old) {
        if (Test-Path $previous) { Remove-Item $previous -Recurse -Force }
        Rename-WithRetry $old 'pgsql.old'
    }
    Rename-WithRetry $fresh 'pgsql'
}

# ---- PostGIS ----
# Unpacked over the PostgreSQL programs; files of an older PostGIS 3 release are replaced by name.
$oldPg = Join-Path $dev 'pgsql.old'
if ((Installed-PostgisVersion) -ne $PostgisVersion) {
    Write-Host "[install] PostGIS $PostgisVersion"
    try {
        Expand-Single (Get-Download 'postgis') (Join-Path $dev 'pgsql')
    } catch {
        # Without PostGIS the database cannot be used at all. If the new release cannot be had now, the one already
        # installed stays (copied from the programs just replaced: built for the same PostgreSQL major version).
        Write-Host "  PostGIS $PostgisVersion could not be installed: $($_.Exception.Message)"
        if (-not (Installed-PostgisVersion) -and (Test-Path (Join-Path $oldPg 'share\extension\postgis.control'))) {
            # Only files the new PostgreSQL does not have, so none of its own programs are replaced.
            & robocopy $oldPg (Join-Path $dev 'pgsql') /E /XC /XN /XO /NFL /NDL /NJH /NJS /NP | Out-Null
            if ($LASTEXITCODE -ge 8) { throw 'PostGIS could not be restored from the previous programs.' }
        }
        if (-not (Installed-PostgisVersion)) { throw 'PostgreSQL has no PostGIS now. Run this script again when the download works.' }
        Write-Host "  Keeping PostGIS $(Installed-PostgisVersion). Run this script again later to move to $PostgisVersion."
        $global:LASTEXITCODE = 0
    }
}

# Existing databases take the new PostGIS release. The server is started for this and stopped again.
if (Test-Path (Join-Path $pgData 'PG_VERSION')) {
    $secrets = Read-NavSecrets $root
    # The port PostgreSQL is set to now; dev-start.ps1 moves it to the one in services.ini on its next start.
    $portLine = @(Get-Content (Join-Path $pgData 'postgresql.conf') | Where-Object { $_ -match '^\s*port\s*=\s*\d+' }) | Select-Object -Last 1
    $pgPort = if ($portLine) { [int]([regex]::Match($portLine, '\d+').Value) } else { $ports.POSTGRES_PORT }
    & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData status *> $null
    $wasRunning = $LASTEXITCODE -eq 0
    if (-not $wasRunning) {
        # Not waited on with -Wait: that would also wait for the server itself, which keeps running.
        Start-Process -FilePath (Join-Path $pgBin 'pg_ctl.exe') -WindowStyle Hidden `
            -ArgumentList @('-D', ('"' + $pgData + '"'), '-l', ('"' + (Join-Path $dev 'postgres.log') + '"'), 'start')
        for ($i = 0; $i -lt 60; $i++) {
            & (Join-Path $pgBin 'pg_isready.exe') -h localhost -p $pgPort *> $null
            if ($LASTEXITCODE -eq 0) { break }
            Start-Sleep -Milliseconds 500
        }
    }
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        if ($secrets) { $env:PGPASSWORD = $secrets.postgres }
        $psql = Join-Path $pgBin 'psql.exe'
        $current = & $psql -h localhost -p $pgPort -U postgres -d navnotam -tAc "SELECT extversion FROM pg_extension WHERE extname = 'postgis'" 2>$null
        if ($LASTEXITCODE -eq 0 -and $current -and $current.Trim() -ne $PostgisVersion) {
            Write-Host "[update] PostGIS in the database, $($current.Trim()) to $PostgisVersion"
            & $psql -h localhost -p $pgPort -U postgres -d navnotam -v ON_ERROR_STOP=1 -c 'ALTER EXTENSION postgis UPDATE;' | Out-Null
            if ($LASTEXITCODE -ne 0) { throw 'ALTER EXTENSION postgis UPDATE failed. The previous programs are kept in .dev\pgsql.old.' }
        } elseif ($LASTEXITCODE -ne 0) {
            Write-Host 'The database could not be checked for its PostGIS version now; scripts\dev-start.ps1 can be run, then this script again.'
        }
    } finally {
        $ErrorActionPreference = $previousPreference
        Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
        if (-not $wasRunning) { & (Join-Path $pgBin 'pg_ctl.exe') -D $pgData stop -m fast | Out-Null }
    }
}
if (Test-Path $oldPg) { Remove-Item $oldPg -Recurse -Force }

# ---- GeoServer ----
$gsWas = Installed-GeoServerVersion
if ($gsWas -ne $GeoServerVersion) {
    Write-Host "[install] GeoServer $GeoServerVersion$(if ($gsWas) { " (was $gsWas)" })"
    $zip = Get-Download 'geoserver'
    Stop-JavaLike '*geoserver*start.jar*'
    Start-Sleep -Seconds 2
    $fresh = Join-Path $dev 'geoserver.new'
    if (Test-Path $fresh) { Remove-Item $fresh -Recurse -Force }
    Expand-Single $zip $fresh
    $old = Join-Path $dev 'geoserver'
    if (Test-Path $old) {
        # Its settings, users, layers and styles stay: the new programs take over the existing data folder.
        Remove-Item (Join-Path $fresh 'data_dir') -Recurse -Force
        Move-Item (Join-Path $old 'data_dir') (Join-Path $fresh 'data_dir')
        Rename-WithRetry $old 'geoserver.old'
    }
    Rename-WithRetry $fresh 'geoserver'
    Remove-Item (Join-Path $dev 'geoserver.old') -Recurse -Force -ErrorAction SilentlyContinue
}

# Keep GeoServer's web port away from the application and anything else on the host, and reachable
# from this computer only: the application is its only client.
$jettyStart = Join-Path $dev 'geoserver\start.ini'
if (Test-Path $jettyStart) {
    $lines = (Get-Content $jettyStart) -replace '^#?\s*jetty\.http\.port=.*', "jetty.http.port=$($ports.GEOSERVER_PORT)" `
        -replace '^#?\s*jetty\.http\.host=.*', 'jetty.http.host=127.0.0.1'
    if (-not ($lines -match '^jetty\.http\.host=127\.0\.0\.1')) { $lines += 'jetty.http.host=127.0.0.1' }
    if (-not ($lines -match "^jetty\.http\.port=$($ports.GEOSERVER_PORT)$")) { $lines += "jetty.http.port=$($ports.GEOSERVER_PORT)" }
    $lines | Set-Content $jettyStart -Encoding ascii
}

# ---- Offline data for the newer features: only downloaded when missing ----

# CesiumJS for the 3D globe (Apache 2.0): the built files from the npm package, served from the application itself.
$CesiumVersion = '1.148.1'
$cesiumDir = Join-Path $root 'src\main\resources\static\vendor\cesium'
if (-not (Test-Path (Join-Path $cesiumDir 'Cesium.js'))) {
    $urls['cesium'] = "https://registry.npmjs.org/cesium/-/cesium-$CesiumVersion.tgz"
    $tgz = Get-Download 'cesium'
    $unpack = Join-Path $dl 'cesium-unpacked'
    Remove-Item $unpack -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $unpack | Out-Null
    & tar.exe -xzf $tgz -C $unpack
    if ($LASTEXITCODE -ne 0) { throw 'Could not unpack CesiumJS.' }
    New-Item -ItemType Directory -Force $cesiumDir | Out-Null
    Copy-Item (Join-Path $unpack 'package\Build\Cesium\*') $cesiumDir -Recurse -Force
    Copy-Item (Join-Path $unpack 'package\LICENSE.md') $cesiumDir -Force
    Write-Host "[ok] CesiumJS $CesiumVersion"
}
# The Knockout library inside Cesium.js finds the global object with (0,eval)("this"), which the page's
# Content-Security-Policy (no 'unsafe-eval') blocks, so the whole library stops loading. Use globalThis
# instead. The bytes are mapped one-to-one (ISO-8859-1), so nothing else in the file changes.
$cesiumJs = Join-Path $cesiumDir 'Cesium.js'
if (Test-Path $cesiumJs) {
    $latin1 = [Text.Encoding]::GetEncoding(28591)
    $text = $latin1.GetString([IO.File]::ReadAllBytes($cesiumJs))
    $evalThis = 'this||(0,eval)("this")'
    if ($text.Contains($evalThis)) {
        [IO.File]::WriteAllBytes($cesiumJs, $latin1.GetBytes($text.Replace($evalThis, 'this||globalThis')))
        Write-Host '[ok] CesiumJS patched to load without eval'
    }
}

# English language data for text recognition (OCR) of scanned PDFs and pictures (Apache 2.0).
$tessdata = Join-Path $dev 'tessdata'
if (-not (Test-Path (Join-Path $tessdata 'eng.traineddata'))) {
    New-Item -ItemType Directory -Force $tessdata | Out-Null
    & curl.exe -fsSL --retry 5 -o (Join-Path $tessdata 'eng.traineddata') 'https://github.com/tesseract-ocr/tessdata_fast/raw/main/eng.traineddata'
    if ($LASTEXITCODE -ne 0) { throw 'Could not download the OCR language data.' }
    Write-Host '[ok] OCR language data'
}

# Land heights and sea depths for the 3D globe (ETOPO1, public domain): the whole world at 2 arc-minutes, and South
# Asia at 1 arc-minute. About 20 minutes; skip with -NoTerrain, or run scripts\get-terrain.py later.
if (-not $NoTerrain) {
    $python = Join-Path $dev 'python\python.exe'
    if (-not (Test-Path $python)) { $python = 'python' }
    $terrain = Join-Path $root 'maps\terrain'
    if (-not (Test-Path (Join-Path $terrain 'world.dem'))) {
        & $python -I (Join-Path $root 'scripts\get-terrain.py') world
        if ($LASTEXITCODE -ne 0) { Write-Host '[warn] World terrain not downloaded; the globe stays smooth there.' }
    }
    if (-not (Test-Path (Join-Path $terrain 'south-asia.dem'))) {
        & $python -I (Join-Path $root 'scripts\get-terrain.py') south-asia 55 -5 105 40 1
        if ($LASTEXITCODE -ne 0) { Write-Host '[warn] South Asia terrain not downloaded.' }
    }
}

# The downloads are only needed again for a re-install, and take several hundred megabytes.
Remove-Item $dl -Recurse -Force -ErrorAction SilentlyContinue

Write-Host "Portable stack ready in .dev\: PostgreSQL $(Installed-PostgresVersion), PostGIS $(Installed-PostgisVersion), GeoServer $(Installed-GeoServerVersion)."
Write-Host 'Next: scripts\dev-start.ps1 (or start.bat).'
