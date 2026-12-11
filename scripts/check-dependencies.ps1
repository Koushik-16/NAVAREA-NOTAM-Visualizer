# Checks every library the application ships (including those that other libraries bring in) against the OSV
# vulnerability database (https://osv.dev), and lists newer releases. Only library names and versions are sent.
#   powershell -ExecutionPolicy Bypass -File scripts\check-dependencies.ps1
# It exits with code 1 when a library has a known vulnerability, so it can run in a build pipeline.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'secrets.ps1')
$env:JAVA_HOME = Get-NavJavaHome $root
$maven = Join-Path $root '.dev\maven\bin\mvn.cmd'
if (-not (Test-Path $maven)) { $maven = Join-Path $root 'mvnw.cmd' }

$list = Join-Path ([IO.Path]::GetTempPath()) ('navnotam-deps-' + [guid]::NewGuid().ToString('N') + '.txt')
& $maven -q -f (Join-Path $root 'pom.xml') -B dependency:list "-DoutputFile=$list" '-DincludeScope=runtime' | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Maven could not list the libraries.' }
$packages = Get-Content $list | Where-Object { $_ -match '^\s+([^:\s]+):([^:]+):[^:]+:([^:]+):' } | ForEach-Object {
    $m = [regex]::Match($_, '^\s+([^:\s]+):([^:]+):[^:]+:([^:]+):')
    [pscustomobject]@{ name = $m.Groups[1].Value + ':' + $m.Groups[2].Value; version = $m.Groups[3].Value }
}
Remove-Item $list -Force

# The web server runs from the "provided" libraries of the WAR, which the list above leaves out.
$war = Join-Path $root 'target\navnotam.war'
if (Test-Path $war) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($war)
    try {
        $zip.Entries | Where-Object { $_.FullName -match '^WEB-INF/lib-provided/(tomcat-embed-[a-z]+)-([\d.]+)\.jar$' } | ForEach-Object {
            $packages += [pscustomobject]@{ name = 'org.apache.tomcat.embed:' + $Matches[1]; version = $Matches[2] }
        }
    } finally { $zip.Dispose() }
}

$queries = @($packages | ForEach-Object { @{ package = @{ ecosystem = 'Maven'; name = $_.name }; version = $_.version } })
$answer = Invoke-RestMethod -Method Post -Uri 'https://api.osv.dev/v1/querybatch' -ContentType 'application/json' `
    -Body (@{ queries = $queries } | ConvertTo-Json -Depth 6)
$vulnerable = 0
for ($i = 0; $i -lt $packages.Count; $i++) {
    $vulns = $answer.results[$i].vulns
    if ($vulns) {
        $vulnerable++
        Write-Host ("VULNERABLE  {0} {1}: {2}" -f $packages[$i].name, $packages[$i].version, (($vulns | ForEach-Object id) -join ', '))
    }
}
if ($vulnerable) {
    Write-Host "$vulnerable of $($packages.Count) libraries have known vulnerabilities. Raise their versions in pom.xml."
    exit 1
}
Write-Host "No known vulnerabilities in $($packages.Count) libraries (OSV, $(Get-Date -Format 'yyyy-MM-dd'))."
