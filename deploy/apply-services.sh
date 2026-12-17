#!/usr/bin/env sh
# Makes every service on this Ubuntu computer follow /opt/navnotam/services.ini, and restarts them. Run it after editing
# that file:
#   sudo sh /opt/navnotam/deploy/apply-services.sh
set -eu
APP=/opt/navnotam
ENVFILE=/etc/navnotam/navnotam.env
[ "$(id -u)" -eq 0 ] || { echo "Run this with sudo." >&2; exit 1; }
. "$APP/scripts/services.sh"
nav_services "$APP/services.ini"
env_value() { sed -n "s/^$1=//p" "$ENVFILE" | tail -1; }
fail() { echo "$1" >&2; exit 1; }

# ---- The database ----
if nav_is_here "$POSTGRES_HOST"; then
    cluster="$(pg_lsclusters -h | awk 'NR == 1 { print $1, $2 }')"
    [ -n "$cluster" ] || fail "There is no PostgreSQL cluster (pg_lsclusters shows none)."
    version="${cluster% *}"
    cluster_name="${cluster#* }"
    etc="/etc/postgresql/$version/$cluster_name"
    if nav_is_loopback "$POSTGRES_HOST"; then listen=localhost; else listen="localhost,$POSTGRES_HOST"; fi
    case "$POSTGRES_HOST" in 0.0.0.0|::) listen='*' ;; esac
    case "$NAV_SIZE" in
        SMALL)  set -- 40 96MB 4MB 512MB ;;
        NORMAL) set -- 100 256MB 8MB 2GB ;;
        LARGE)  set -- 200 1GB 16MB 8GB ;;
    esac
    install -d "$etc/conf.d"
    old_port="$(pg_lsclusters -h | awk 'NR == 1 { print $3 }')"
    others="$(cd / && runuser -u postgres -- psql -p "$old_port" -d postgres -tAc "SELECT count(*) FROM pg_database WHERE NOT datistemplate AND datname NOT IN ('postgres', '$POSTGRES_DATABASE')" 2>/dev/null || echo 0)"
    {
        echo "# Written by $APP/deploy/apply-services.sh from $APP/services.ini; changes here are replaced."
        echo "port = $POSTGRES_PORT"
        if [ "$others" -gt 0 ]; then
            # Its memory, connections and address are the business of those other programs too.
            echo "# $others other databases use this PostgreSQL, so its other settings are left as they are."
        else
            echo "listen_addresses = '$listen'"
            echo "max_connections = $1"
            echo "shared_buffers = '$2'"
            echo "work_mem = '$3'"
            echo "effective_cache_size = '$4'"
        fi
    } > "$etc/conf.d/navnotam.conf.new"
    # Other computers on the same network may use this one database, with a password, only when it has a network address.
    hba="$etc/pg_hba.conf"
    mark='# navnotam: from services.ini'
    grep -v "$mark\$" "$hba" > "$hba.new" || true
    if ! nav_is_loopback "$POSTGRES_HOST"; then
        echo "host $POSTGRES_DATABASE $POSTGRES_USER,navnotam_gis samenet scram-sha-256 $mark" >> "$hba.new"
    fi
    if ! cmp -s "$etc/conf.d/navnotam.conf.new" "$etc/conf.d/navnotam.conf" || ! cmp -s "$hba.new" "$hba"; then
        mv "$etc/conf.d/navnotam.conf.new" "$etc/conf.d/navnotam.conf"
        # Written into the file that is there, which keeps its owner and permissions.
        cat "$hba.new" > "$hba"
        systemctl restart "postgresql@$version-$cluster_name"
    fi
    rm -f "$etc/conf.d/navnotam.conf.new" "$hba.new"
    i=0
    while ! pg_isready -q -p "$POSTGRES_PORT" && [ $i -lt 30 ]; do i=$((i + 1)); sleep 1; done

    db_password="$(env_value DB_PASSWORD)"
    gis_password="$(env_value GEOSERVER_DB_PASSWORD)"
    case "$db_password$gis_password" in *\'*|*\\*) fail "The database passwords in $ENVFILE may not hold ' or \\." ;; esac
    [ -n "$db_password" ] || fail "DB_PASSWORD is missing in $ENVFILE."
    [ -n "$gis_password" ] || gis_password="$(openssl rand -hex 24)"
    # Given on standard input, so the passwords are in no command line.
    (cd / && runuser -u postgres -- psql -q -v ON_ERROR_STOP=1 -p "$POSTGRES_PORT" -d postgres) <<EOF
SET password_encryption = 'scram-sha-256';
SELECT 'CREATE ROLE $POSTGRES_USER LOGIN' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$POSTGRES_USER') \gexec
SELECT 'CREATE ROLE navnotam_gis LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'navnotam_gis') \gexec
ALTER ROLE $POSTGRES_USER PASSWORD '$db_password';
ALTER ROLE navnotam_gis PASSWORD '$gis_password';
ALTER ROLE navnotam_gis SET default_transaction_read_only = on;
SELECT 'CREATE DATABASE $POSTGRES_DATABASE OWNER $POSTGRES_USER' WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = '$POSTGRES_DATABASE') \gexec
REVOKE ALL ON DATABASE $POSTGRES_DATABASE FROM PUBLIC;
GRANT CONNECT ON DATABASE $POSTGRES_DATABASE TO $POSTGRES_USER, navnotam_gis;
\connect $POSTGRES_DATABASE
SET client_min_messages = warning;
CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pg_trgm;
EOF
    echo "Database: $listen port $POSTGRES_PORT"
else
    echo "Database: on $POSTGRES_HOST port $POSTGRES_PORT"
fi

# ---- Memory ----
install -d /etc/systemd/system/navnotam.service.d /etc/systemd/system/navnotam-geoserver.service.d
printf '[Service]\nEnvironment="JAVA_MEMORY=-Xmx%s" "JAVA_TUNING=%s"\n' "$APP_MEMORY" "$JAVA_TUNING" > /etc/systemd/system/navnotam.service.d/size.conf

# ---- GeoServer ----
if [ -d "$APP/geoserver" ]; then
    bind="$GEOSERVER_HOST"
    if nav_is_loopback "$bind"; then bind=127.0.0.1; fi
    printf '[Service]\nEnvironment="JAVA_MEMORY=-Xmx%s"\n' "$GEOSERVER_MEMORY" > /etc/systemd/system/navnotam-geoserver.service.d/size.conf
    ini="$APP/geoserver/start.ini"
    { grep -v '^#\{0,1\}[[:space:]]*jetty\.http\.\(host\|port\)=' "$ini" || true; printf 'jetty.http.host=%s\njetty.http.port=%s\n' "$bind" "$GEOSERVER_PORT"; } > "$ini.new"
    cat "$ini.new" > "$ini"
    rm -f "$ini.new"
fi
systemctl daemon-reload
if [ -d "$APP/geoserver" ] && nav_is_here "$GEOSERVER_HOST" && [ "$GEOSERVER_ENABLED" = yes ]; then
    systemctl restart navnotam-geoserver
    url="http://$bind:$GEOSERVER_PORT/geoserver"
    [ "$bind" != 0.0.0.0 ] || url="http://127.0.0.1:$GEOSERVER_PORT/geoserver"
    i=0
    until curl -fs -o /dev/null "$url/web/" || [ $i -ge 90 ]; do i=$((i + 1)); sleep 1; done
    # The delivered passwords are known to everybody: replaced at the first start. curl reads them from standard input.
    password="$(env_value GEOSERVER_PASSWORD)"
    ask() { # password, then curl options
        _p="$1"; shift
        printf 'user = "admin:%s"\n' "$_p" | curl -fsS -K - "$@"
    }
    if ask geoserver -o /dev/null "$url/rest/about/version.json" 2>/dev/null; then
        umask 077
        body="$(mktemp)"
        printf '{"newPassword":"%s"}' "$password" > "$body"
        ask geoserver -X PUT -H 'Content-Type: application/json' -d "@$body" -o /dev/null "$url/rest/security/self/password"
        i=0
        until ask "$password" -o /dev/null "$url/rest/about/version.json" 2>/dev/null || [ $i -ge 30 ]; do i=$((i + 1)); sleep 1; done
        printf '{"oldMasterPassword":"geoserver","newMasterPassword":"%s"}' "$password" > "$body"
        ask "$password" -X PUT -H 'Content-Type: application/json' -d "@$body" -o /dev/null "$url/rest/security/masterpw.json" || echo "GeoServer's master password was not changed."
        rm -f "$body"
        umask 022
        if ask geoserver -o /dev/null "$url/rest/about/version.json" 2>/dev/null; then fail "GeoServer still accepts its default password."; fi
        echo "Replaced GeoServer's default passwords"
    fi
    echo "GeoServer: $bind port $GEOSERVER_PORT"
elif systemctl is-active -q navnotam-geoserver 2>/dev/null; then
    systemctl stop navnotam-geoserver
fi
if [ "$GEOSERVER_ENABLED" = yes ] && nav_is_here "$GEOSERVER_HOST" && [ ! -d "$APP/geoserver" ]; then
    echo "GeoServer is not installed here, so browsers draw the maps themselves (install-ubuntu.sh --geoserver adds it)."
fi

# ---- nginx ----
if command -v nginx >/dev/null 2>&1 && [ "$APP_BEHIND_PROXY" = yes ] && [ -f /etc/navnotam/tls/cert.pem ]; then
    upstream="$APP_HOST"
    case "$upstream" in 0.0.0.0|::|localhost) upstream=127.0.0.1 ;; esac
    # This site answers for the computer's own names and addresses; other sites of this nginx keep theirs.
    names="$(cat /etc/navnotam/name 2>/dev/null || true) $(hostname) localhost"
    for a in $(hostname -I); do case "$a" in *:*) ;; *) names="$names $a" ;; esac; done
    names="$(printf '%s\n' $names | sort -u | tr '\n' ' ')"
    sed -e "s#@APP@#$upstream:$APP_PORT#g" -e "s#@NAMES@#$names#g" "$APP/deploy/nginx-navnotam.conf" > /etc/nginx/sites-available/navnotam
    ln -sf ../sites-available/navnotam /etc/nginx/sites-enabled/navnotam
    nginx -t -q
    systemctl reload-or-restart nginx
    echo "nginx: https, to $upstream:$APP_PORT"
fi

# ---- The application ----
systemctl restart navnotam
echo "Application: $APP_HOST port $APP_PORT, size $NAV_SIZE"
