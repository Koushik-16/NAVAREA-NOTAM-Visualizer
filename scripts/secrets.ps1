# Shared by the start, stop, build and setup scripts: the addresses and ports (services.ini), the passwords, and the Java to use.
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

# ---- Addresses and ports ----

# Whether an address is this computer's own.
function Test-NavLocalHost([string]$name) {
    if ($name -in '127.0.0.1', 'localhost', '::1', '0.0.0.0', '::' -or $name -eq $env:COMPUTERNAME) { return $true }
    $own = @([Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces() |
        ForEach-Object { $_.GetIPProperties().UnicastAddresses } | ForEach-Object { $_.Address.ToString() })
    if ($own -contains $name) { return $true }
    $parsed = $null
    if ([Net.IPAddress]::TryParse($name, [ref]$parsed)) { return $false }
    try { return [bool]([Net.Dns]::GetHostAddresses($name) | Where-Object { $own -contains $_.ToString() }) } catch { return $false }
}

# services.ini in the project folder (ports.ini before it), as an object with the same names. Also:
#   PostgresHere, GeoserverHere     the service runs on this computer, so the scripts here start and stop it
#   PostgresClient, GeoserverClient the address to reach it at from this computer
#   AppUrl                          where the browser on this computer finds the application
#   Size, AppMemory, GeoserverMemory, JavaOptions
function Get-NavServices([string]$root) {
    $s = [ordered]@{
        APP_HOST = '127.0.0.1'; APP_PORT = 8095; APP_HTTPS_CERT = ''; APP_HTTPS_KEY = ''; APP_BEHIND_PROXY = 'no'; APP_ALLOW_HTTP = 'no'
        POSTGRES_HOST = '127.0.0.1'; POSTGRES_PORT = 5433; POSTGRES_DATABASE = 'navnotam'; POSTGRES_USER = 'navnotam'; POSTGRES_HOST_FOR_GEOSERVER = ''
        GEOSERVER_ENABLED = 'yes'; GEOSERVER_HOST = '127.0.0.1'; GEOSERVER_PORT = 8600; SIZE = 'AUTO'
    }
    foreach ($name in 'ports.ini', 'services.ini') {
        $file = Join-Path $root $name
        if (-not (Test-Path $file)) { continue }
        foreach ($line in Get-Content $file) {
            if ($line -notmatch '^\s*([A-Z_]+)\s*=\s*(.*?)\s*$') { continue }
            $key = $Matches[1]; $value = $Matches[2]
            if (-not $s.Contains($key) -or $value -eq '') { continue }
            if ($key -like '*_PORT') {
                $number = 0
                if (-not [int]::TryParse($value, [ref]$number) -or $number -lt 1 -or $number -gt 65535) {
                    throw "${name}: $key must be a number from 1024 to 65535 (it is '$value')."
                }
                $value = $number
            }
            # What is read here reaches command lines and settings files, so only plain addresses and names pass.
            if ($key -like '*_HOST*' -and $value -notmatch '^[A-Za-z0-9.:-]{1,253}$') { throw "${name}: $key must be an IP address or a computer name (it is '$value')." }
            if ($key -in 'POSTGRES_DATABASE', 'POSTGRES_USER' -and $value -notmatch '^[A-Za-z_][A-Za-z0-9_]{0,62}$') { throw "${name}: $key may hold only letters, digits and _ (it is '$value')." }
            $s[$key] = $value
        }
    }
    $services = [pscustomobject]$s
    $loopback = '127.0.0.1', 'localhost', '::1'
    $useGeoserver = $services.GEOSERVER_ENABLED -notmatch '^(no|false|off|0)$'
    $postgresHere = Test-NavLocalHost $services.POSTGRES_HOST
    $geoserverHere = $useGeoserver -and (Test-NavLocalHost $services.GEOSERVER_HOST)
    $here = @($services.APP_PORT)
    if ($postgresHere) { $here += $services.POSTGRES_PORT }
    if ($geoserverHere) { $here += $services.GEOSERVER_PORT }
    if (@($here | Select-Object -Unique).Count -ne $here.Count) { throw 'services.ini: the ports of the services on this computer must all be different.' }

    $memoryGb = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB)
    $size = "$($services.SIZE)".ToUpperInvariant()
    if ($size -eq 'AUTO') {
        $size = if ($memoryGb -lt 6 -or [Environment]::ProcessorCount -le 2) { 'SMALL' } elseif ($memoryGb -ge 24 -and [Environment]::ProcessorCount -ge 8) { 'LARGE' } else { 'NORMAL' }
    }
    if ($size -notin 'SMALL', 'NORMAL', 'LARGE') { throw "services.ini: SIZE must be AUTO, SMALL, NORMAL or LARGE (it is '$($services.SIZE)')." }
    $memory = @{ SMALL = @('512m', '512m'); NORMAL = @('1536m', '1g'); LARGE = @('4g', '2g') }[$size]
    # The serial collector needs the least memory beside the heap itself.
    $options = if ($size -eq 'SMALL') { @('-XX:+UseSerialGC', '-Xss512k') } else { @('-XX:+UseG1GC', '-XX:+UseStringDeduplication') }
    # Out of memory: stop, and be started again, rather than go on half broken. Nobody is signed out by it.
    $options += '-XX:+ExitOnOutOfMemoryError'

    $secure = [bool]$services.APP_HTTPS_CERT
    $appName = if ($services.APP_HOST -in ($loopback + '0.0.0.0', '::')) { 'localhost' } else { $services.APP_HOST }
    foreach ($extra in @{
            UseGeoserver = $useGeoserver; PostgresHere = $postgresHere; GeoserverHere = $geoserverHere
            PostgresLoopback = $services.POSTGRES_HOST -in $loopback; GeoserverLoopback = $services.GEOSERVER_HOST -in $loopback
            PostgresClient = $(if ($postgresHere) { 'localhost' } else { $services.POSTGRES_HOST })
            GeoserverClient = $(if ($services.GEOSERVER_HOST -in '0.0.0.0', '::', 'localhost') { '127.0.0.1' } else { $services.GEOSERVER_HOST })
            AppUrl = "http$(if ($secure) { 's' })://${appName}:$($services.APP_PORT)/navnotam/"; AppSecure = $secure
            Size = $size; AppMemory = $memory[0]; GeoserverMemory = $memory[1]; JavaOptions = $options
        }.GetEnumerator()) { $services | Add-Member -NotePropertyName $extra.Key -NotePropertyValue $extra.Value -Force }
    return $services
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
    # java prints its settings to the error output, which Windows PowerShell would otherwise stop at.
    $ErrorActionPreference = 'Continue'
    $candidates = [System.Collections.Generic.List[string]]::new()
    foreach ($value in @($env:NAVNOTAM_JAVA_HOME, $env:JAVA_HOME)) { if ($value) { $candidates.Add($value) } }
    foreach ($command in @(Get-Command java.exe -All -ErrorAction SilentlyContinue)) {
        # Oracle's installer puts a small launcher in ...\javapath; the JDK itself is found through java's own settings.
        try {
            $found = (& $command.Source -XshowSettings:properties -version 2>&1 | ForEach-Object { "$_" } | Select-String '^\s*java\.home\s*=\s*(.+)$' |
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
