# Shared by the start, stop, build and setup scripts: the ports (ports.ini), the passwords, and the Java to use.
#
# Passwords are kept in two copies, both readable by this Windows account only:
#   secrets\passwords.json                                  in the project folder, so the folder carries them to
#                                                           another (offline) computer;
#   %USERPROFILE%\.navnotam\secrets\<installation id>.json   outside it (or in NAVNOTAM_SECRETS_DIR), so they
#                                                           survive if the project folder is replaced.
# Either copy restores the other when it is missing. change-passwords.bat replaces them all.
# The project-folder copy holds every password of this installation: share the folder only with people who
# may have them, and never upload it to a public place.
#
# Dot-source it:  . (Join-Path $PSScriptRoot 'secrets.ps1')

function Restrict-ToMe($path) {
    # Removes inherited access and leaves this Windows account as the only one that can open it.
    if (Test-Path $path -PathType Container) {
        & icacls $path /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)F" | Out-Null
    } else {
        & icacls $path /inheritance:r /grant:r "$($env:USERNAME):(F)" | Out-Null
    }
}

# ---- Ports ----

# APP_PORT, POSTGRES_PORT and GEOSERVER_PORT from ports.ini in the project folder, as numbers.
function Get-NavPorts([string]$root) {
    $ports = [ordered]@{ APP_PORT = 8095; POSTGRES_PORT = 5433; GEOSERVER_PORT = 8600 }
    $file = Join-Path $root 'ports.ini'
    if (Test-Path $file) {
        foreach ($line in Get-Content $file) {
            if ($line -match '^\s*(APP_PORT|POSTGRES_PORT|GEOSERVER_PORT)\s*=\s*(\S*)\s*$') {
                $value = 0
                if (-not [int]::TryParse($Matches[2], [ref]$value) -or $value -lt 1024 -or $value -gt 65535) {
                    throw "ports.ini: $($Matches[1]) must be a number from 1024 to 65535 (it is '$($Matches[2])')."
                }
                $ports[$Matches[1]] = $value
            }
        }
    }
    if (@($ports.Values | Select-Object -Unique).Count -ne 3) { throw 'ports.ini: the three ports must all be different.' }
    return [pscustomobject]$ports
}

# ---- Passwords ----

function Get-NavSecretsDir {
    if ($env:NAVNOTAM_SECRETS_DIR) { return $env:NAVNOTAM_SECRETS_DIR }
    return Join-Path $env:USERPROFILE '.navnotam\secrets'
}

function Get-NavInstanceId([string]$root) {
    $dev = Join-Path $root '.dev'
    New-Item -ItemType Directory -Force $dev | Out-Null
    $idFile = Join-Path $dev 'instance-id'
    if (-not (Test-Path $idFile)) {
        [guid]::NewGuid().ToString('N') | Set-Content $idFile -Encoding ascii
    }
    $id = (Get-Content $idFile -Raw).Trim()
    if ($id -notmatch '^[0-9a-f]{32}$') { throw ".dev\instance-id is damaged. Delete it and start again." }
    return $id
}

# The copy in the project folder.
function Get-NavLocalSecretsFile([string]$root) {
    $dir = Join-Path $root 'secrets'
    if (-not (Test-Path $dir)) {
        New-Item -ItemType Directory -Force $dir | Out-Null
        Restrict-ToMe $dir
    }
    return Join-Path $dir 'passwords.json'
}

# The copy outside the project folder. Passwords an earlier version kept in .dev\secrets.json move to both copies.
function Get-NavSecretsFile([string]$root) {
    $dir = Get-NavSecretsDir
    if (-not (Test-Path $dir)) {
        New-Item -ItemType Directory -Force $dir | Out-Null
        Restrict-ToMe $dir
    }
    $file = Join-Path $dir ((Get-NavInstanceId $root) + '.json')
    $legacy = Join-Path $root '.dev\secrets.json'
    if (Test-Path $legacy) {
        if (-not (Test-Path $file)) {
            Copy-Item $legacy $file
            Restrict-ToMe $file
        }
        Remove-Item $legacy -Force
    }
    return $file
}

function Read-SecretsFrom($file) {
    try {
        return Get-Content $file -Raw -ErrorAction Stop | ConvertFrom-Json
    } catch {
        throw "Cannot read $file. It may belong to another Windows account (for example after copying the folder from another computer). Run  icacls `"$file`" /reset  and start again."
    }
}

# The passwords as an object (postgres, navnotam, geoserver, gis), or $null when this installation has none yet.
# Whichever copy is missing is written again from the other.
function Read-NavSecrets([string]$root) {
    $outside = Get-NavSecretsFile $root
    $inside = Get-NavLocalSecretsFile $root
    $secrets = $null
    if (Test-Path $outside) {
        $secrets = Read-SecretsFrom $outside
    } elseif (Test-Path $inside) {
        # A folder brought from another computer: its own copy has the passwords its database was given.
        $secrets = Read-SecretsFrom $inside
    }
    if ($secrets) {
        $json = $secrets | ConvertTo-Json
        foreach ($file in @($outside, $inside)) {
            $current = if (Test-Path $file) { (Get-Content $file -Raw -ErrorAction SilentlyContinue) } else { $null }
            if (-not $current -or $current.Trim() -ne $json.Trim()) {
                $json | Set-Content $file -Encoding ascii
                Restrict-ToMe $file
            }
        }
    }
    return $secrets
}

# Writes both copies. Returns the path of the copy in the project folder.
function Save-NavSecrets([string]$root, $secrets) {
    $json = $secrets | ConvertTo-Json
    $inside = Get-NavLocalSecretsFile $root
    foreach ($file in @((Get-NavSecretsFile $root), $inside)) {
        $json | Set-Content $file -Encoding ascii
        Restrict-ToMe $file
    }
    return $inside
}

# 30 random letters and digits, so they never need quoting in SQL, JSON or a command line.
function New-Secret {
    $bytes = New-Object byte[] 32
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    ([Convert]::ToBase64String($bytes) -replace '[^A-Za-z0-9]', '').Substring(0, 30)
}

# ---- Java ----

# The JDK installed on this computer: NAVNOTAM_JAVA_HOME if set, else JAVA_HOME, else the java on the PATH.
# Java 17 or newer is needed; the application is compiled for Java 17, so it runs on 17 and every later version.
function Get-NavJavaHome([string]$root) {
    $candidates = [System.Collections.Generic.List[string]]::new()
    foreach ($value in @($env:NAVNOTAM_JAVA_HOME, $env:JAVA_HOME)) { if ($value) { $candidates.Add($value) } }
    foreach ($command in @(Get-Command java.exe -All -ErrorAction SilentlyContinue)) {
        # Oracle's installer puts a small launcher in ...\javapath; the JDK itself is found through java's own settings.
        try {
            $found = (& $command.Source -XshowSettings:properties -version 2>&1 | Select-String '^\s*java\.home\s*=\s*(.+)$' |
                Select-Object -First 1).Matches.Groups[1].Value.Trim()
            if ($found) { $candidates.Add($found) }
        } catch { }
    }
    $skipped = @()
    foreach ($candidate in $candidates) {
        $java = Join-Path $candidate 'bin\java.exe'
        if (-not (Test-Path $java)) { continue }
        $release = Join-Path $candidate 'release'
        $version = if (Test-Path $release) { (Select-String -Path $release -Pattern '^JAVA_VERSION="([0-9]+)' | Select-Object -First 1).Matches.Groups[1].Value } else { $null }
        if ($version -and [int]$version -ge 17) { return $candidate }
        $skipped += "Java $version at $candidate"
    }
    if ($skipped) { throw "Java 17 or newer is needed; found only: $($skipped -join '; '). Install a JDK 17 or newer, or set NAVNOTAM_JAVA_HOME." }
    throw 'No Java found. Install a JDK 17 or newer (for example Eclipse Temurin), or set JAVA_HOME or NAVNOTAM_JAVA_HOME to its folder.'
}
