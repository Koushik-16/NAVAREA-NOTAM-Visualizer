# Backs up the database and the kept original files, keeping the 14 most recent backups.
#   powershell -ExecutionPolicy Bypass -File scripts\backup.ps1 [-Target D:\navnotam-backups]
#
# Restore: create an empty database, then
#   .dev\pgsql\bin\pg_restore.exe -h localhost -p <POSTGRES_PORT from services.ini> -U postgres -d navnotam --clean --if-exists <file>.dump
# and unpack the matching warning-files zip into the project folder. Maps are not included (they are large
# and can be copied back from their source); copy the maps folder separately if needed.
#
# A backup holds account password hashes and the security log: keep it where only administrators can read it.
param([string]$Target)
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
if (-not $Target) { $Target = Join-Path $root 'backups' }
New-Item -ItemType Directory -Force $Target | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
. (Join-Path $PSScriptRoot 'secrets.ps1')
$secrets = Read-NavSecrets $root
if (-not $secrets) { throw 'No passwords for this installation yet. Start it once with start.bat first.' }
$services = Get-NavServices $root
$pgDump = Join-Path $root '.dev\pgsql\bin\pg_dump.exe'

$dump = Join-Path $Target "navnotam-$stamp.dump"
$env:PGPASSWORD = $secrets.postgres
try {
    # Custom format: compressed, and pg_restore can restore all of it or single tables.
    & $pgDump -h $services.PostgresClient -p $services.POSTGRES_PORT -U postgres -d $services.POSTGRES_DATABASE -Fc -f $dump
    if ($LASTEXITCODE -ne 0) { throw "pg_dump failed with exit code $LASTEXITCODE" }
} finally {
    Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
}

$originals = Join-Path $root 'warning-files'
if (Test-Path $originals) {
    Compress-Archive -Path $originals -DestinationPath (Join-Path $Target "warning-files-$stamp.zip") -CompressionLevel Optimal
}

# Keep the 14 newest of each kind.
foreach ($pattern in 'navnotam-*.dump', 'warning-files-*.zip') {
    Get-ChildItem $Target -Filter $pattern | Sort-Object LastWriteTime -Descending | Select-Object -Skip 14 | Remove-Item -Force
}
Write-Host "Backup written to $Target ($stamp)"
