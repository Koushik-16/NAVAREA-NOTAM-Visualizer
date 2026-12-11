# Builds target\navnotam.war. Tests run by default.
#   powershell -ExecutionPolicy Bypass -File build.ps1               build, offline
#   powershell -ExecutionPolicy Bypass -File build.ps1 -SkipTests
#   powershell -ExecutionPolicy Bypass -File build.ps1 -Online       build, fetching anything missing from Maven Central
#
# Offline: every library and Maven plugin the build needs is kept in .dev\m2repo inside this folder, so the build
# runs on a computer with no network. -Online is needed only after a library version in pom.xml has changed; it
# adds the new versions to .dev\m2repo, after which offline builds work again.
param([switch]$SkipTests, [switch]$Online)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$maven = Join-Path $root '.dev\maven\bin\mvn.cmd'
$repository = Join-Path $root '.dev\m2repo'

# Downloads Maven and the other tools on first use. Nothing is installed system-wide.
if (-not (Test-Path $maven)) {
    & (Join-Path $root 'scripts\dev-setup.ps1')
}

# A running copy of the application locks the file that is about to be replaced.
Get-CimInstance Win32_Process -Filter "Name = 'java.exe'" |
    Where-Object { $_.CommandLine -like '*navnotam.war*' } |
    ForEach-Object {
        Write-Host 'Stopping the running application'
        Stop-Process -Id $_.ProcessId -Force -Confirm:$false
    }
Start-Sleep -Seconds 1

# Java 25 if bundled (.dev\jdk25) or named in NAVNOTAM_JAVA_HOME, otherwise Java 21. The result runs on both.
. (Join-Path $root 'scripts\secrets.ps1')
$env:JAVA_HOME = Get-NavJavaHome $root
$arguments = @('-f', (Join-Path $root 'pom.xml'), '-B', "-Dmaven.repo.local=$repository", 'clean', 'package')
if ($SkipTests) { $arguments += '-DskipTests' }
$offline = -not $Online
if ($offline -and -not (Test-Path $repository)) {
    Write-Host 'No libraries in .dev\m2repo yet, so this first build fetches them (needs the network once).'
    $offline = $false
}
if ($offline) { $arguments = @('--offline') + $arguments }

Write-Host ('Building' + $(if ($offline) { ' offline' } else { ' (fetching missing libraries)' }) + '...')
& $maven @arguments
if ($LASTEXITCODE -ne 0) {
    if ($offline) { throw 'The build failed. If a library is reported missing, run  build.ps1 -Online  once on a computer with a network.' }
    throw 'The build failed. See the messages above.'
}

Write-Host ''
Write-Host 'Build finished: target\navnotam.war'
Write-Host 'Start it with start.bat'
