# Reads services.ini for the shell scripts (start.sh, deploy/*.sh). Source it, then call  nav_services <file>.
# Sets APP_HOST, APP_PORT, ... with the names used in the file, and APP_SCHEME, APP_MEMORY, GEOSERVER_MEMORY, JAVA_TUNING.
# The file is read, never run: a value can hold only letters, digits and . _ / : -

nav_value() { # file name default
    _v="$(sed -n "s/^[[:space:]]*$2[[:space:]]*=[[:space:]]*//p" "$1" 2>/dev/null | tr -d '\r' | sed 's/[[:space:]]*$//' | tail -1)"
    [ -n "$_v" ] || _v="$3"
    case "$_v" in
        *[!A-Za-z0-9._/:-]*) echo "services.ini: $2 holds a character that is not allowed." >&2; return 1 ;;
    esac
    printf '%s' "$_v"
}

nav_port() { # name value
    case "$2" in
        ''|*[!0-9]*) echo "services.ini: $1 must be a number (it is '$2')." >&2; return 1 ;;
    esac
    if [ "$2" -lt 1 ] || [ "$2" -gt 65535 ]; then
        echo "services.ini: $1 must be a number from 1 to 65535 (it is $2)." >&2
        return 1
    fi
}

# Whether an address is this computer's own.
nav_is_here() {
    case "$1" in
        127.0.0.1|localhost|::1|0.0.0.0|::) return 0 ;;
    esac
    [ "$1" = "$(hostname)" ] && return 0
    for _a in $(hostname -I 2>/dev/null || true); do [ "$_a" = "$1" ] && return 0; done
    return 1
}

nav_is_loopback() {
    case "$1" in 127.0.0.1|localhost|::1) return 0 ;; *) return 1 ;; esac
}

nav_services() {
    _f="$1"
    APP_HOST="$(nav_value "$_f" APP_HOST 127.0.0.1)" || return 1
    APP_PORT="$(nav_value "$_f" APP_PORT 8095)" || return 1
    APP_HTTPS_CERT="$(nav_value "$_f" APP_HTTPS_CERT '')" || return 1
    APP_BEHIND_PROXY="$(nav_value "$_f" APP_BEHIND_PROXY no)" || return 1
    POSTGRES_HOST="$(nav_value "$_f" POSTGRES_HOST 127.0.0.1)" || return 1
    POSTGRES_PORT="$(nav_value "$_f" POSTGRES_PORT 5433)" || return 1
    POSTGRES_DATABASE="$(nav_value "$_f" POSTGRES_DATABASE navnotam)" || return 1
    POSTGRES_USER="$(nav_value "$_f" POSTGRES_USER navnotam)" || return 1
    GEOSERVER_ENABLED="$(nav_value "$_f" GEOSERVER_ENABLED yes)" || return 1
    GEOSERVER_HOST="$(nav_value "$_f" GEOSERVER_HOST 127.0.0.1)" || return 1
    GEOSERVER_PORT="$(nav_value "$_f" GEOSERVER_PORT 8600)" || return 1
    NAV_SIZE="$(nav_value "$_f" SIZE AUTO)" || return 1
    nav_port APP_PORT "$APP_PORT" && nav_port POSTGRES_PORT "$POSTGRES_PORT" && nav_port GEOSERVER_PORT "$GEOSERVER_PORT" || return 1
    APP_SCHEME=http
    [ -z "$APP_HTTPS_CERT" ] || APP_SCHEME=https

    _gb="$(awk '/^MemTotal/ { printf "%d", $2 / 1048576 + 0.5 }' /proc/meminfo 2>/dev/null || echo 8)"
    _cpus="$(nproc 2>/dev/null || echo 4)"
    if [ "$NAV_SIZE" = AUTO ]; then
        if [ "$_gb" -lt 6 ] || [ "$_cpus" -le 2 ]; then NAV_SIZE=SMALL
        elif [ "$_gb" -ge 24 ] && [ "$_cpus" -ge 8 ]; then NAV_SIZE=LARGE
        else NAV_SIZE=NORMAL; fi
    fi
    # Out of memory: stop, and be started again, rather than go on half broken. Nobody is signed out by it.
    case "$NAV_SIZE" in
        SMALL)  APP_MEMORY=512m;  GEOSERVER_MEMORY=512m; JAVA_TUNING="-XX:+UseSerialGC -Xss512k -XX:+ExitOnOutOfMemoryError" ;;
        NORMAL) APP_MEMORY=1536m; GEOSERVER_MEMORY=1g;   JAVA_TUNING="-XX:+UseG1GC -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError" ;;
        LARGE)  APP_MEMORY=4g;    GEOSERVER_MEMORY=2g;   JAVA_TUNING="-XX:+UseG1GC -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError" ;;
        *) echo "services.ini: SIZE must be AUTO, SMALL, NORMAL or LARGE (it is '$NAV_SIZE')." >&2; return 1 ;;
    esac
}
