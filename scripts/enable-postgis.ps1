# Enables PostGIS and pg_trgm in a database, then checks that they work. Safe to run repeatedly.
#
# Local development database (the defaults):
#   powershell -ExecutionPolicy Bypass -File scripts\enable-postgis.ps1
#
# Hosted server, as a PostgreSQL superuser (psql asks for the password):
#   powershell -ExecutionPolicy Bypass -File scripts\enable-postgis.ps1 -DbHost db.example.org -Port 5432 -SuperUser postgres
param(
    [string]$DbHost = 'localhost',
    # Default: POSTGRES_PORT from services.ini.
    [int]$Port = 0,
    [string]$Database = 'navnotam',
    [string]$SuperUser = 'postgres',
    [string]$Psql = ''
)
$ErrorActionPreference = 'Stop'
if (-not $Port) {
    . (Join-Path $PSScriptRoot 'secrets.ps1')
    $Port = (Get-NavServices (Split-Path -Parent $PSScriptRoot)).POSTGRES_PORT
}

if (-not $Psql) {
    $bundled = Join-Path (Split-Path -Parent $PSScriptRoot) '.dev\pgsql\bin\psql.exe'
    $Psql = if (Test-Path $bundled) { $bundled } else { 'psql' }
}

function Query($sql) {
    $out = & $Psql -h $DbHost -p $Port -U $SuperUser -d $Database -v ON_ERROR_STOP=1 -tAc $sql
    if ($LASTEXITCODE -ne 0) { throw "psql failed on $DbHost`:$Port/$Database" }
    return $out
}

$available = Query "SELECT count(*) FROM pg_available_extensions WHERE name = 'postgis'"
if ($available -ne '1') {
    throw "PostGIS is not installed on this PostgreSQL server. Install the PostGIS package for this PostgreSQL version first (on Windows: Stack Builder or the OSGeo bundle), then run this again."
}

Query 'CREATE EXTENSION IF NOT EXISTS postgis' | Out-Null
Query 'CREATE EXTENSION IF NOT EXISTS pg_trgm' | Out-Null

$version = Query 'SELECT postgis_lib_version()'
$check = Query "SELECT ST_AsText(ST_Centroid(ST_MakeEnvelope(70, 10, 72, 12, 4326)))"
if ($check -ne 'POINT(71 11)') { throw "PostGIS is enabled but its spatial check returned: $check" }

Write-Host "PostGIS $version is enabled in '$Database' on ${DbHost}:$Port, and its spatial check passed."
