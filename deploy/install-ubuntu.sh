#!/usr/bin/env sh
# Installs (or updates) the NAVAREA / NOTAM Visualizer as a service on Ubuntu 22.04, 24.04 or newer.
#
#   sudo sh deploy/install-ubuntu.sh [--geoserver geoserver-2.28.6-bin.zip] [--name charts.example.org] [--no-nginx]
#
#   --geoserver FILE   also run GeoServer on this computer, from the "Platform Independent Binary" zip of geoserver.org
#   --name NAME        the name or address people type in the browser (default: this computer's address)
#   --no-nginx         do not put nginx in front (then the application answers at APP_HOST:APP_PORT itself)
#
# Run it from the project folder, after building (sh build.sh) or with target/navnotam.war copied from Windows.
# What it does, each step only when it is still needed, so it can be run again to update:
#   1. installs Java, PostgreSQL with PostGIS, and nginx from Ubuntu's own packages
#   2. makes the database and its accounts, with random passwords kept in /etc/navnotam/navnotam.env
#   3. copies the application to /opt/navnotam (maps and warning files already there are kept)
#   4. makes the services navnotam and, if asked for, navnotam-geoserver, which start with the computer
#   5. sets nginx up with HTTPS, with a certificate of its own unless /etc/navnotam/tls/{cert,key}.pem are there
# Addresses and ports come from services.ini. A service with another computer's address there is not installed here.
set -eu

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP=/opt/navnotam
CONF=/etc/navnotam
ENVFILE=$CONF/navnotam.env
GEOSERVER_ZIP=""
NAME=""
NGINX=yes
while [ $# -gt 0 ]; do
    case "$1" in
        --geoserver) GEOSERVER_ZIP="${2:?--geoserver needs the zip file}"; shift 2 ;;
        --name) NAME="${2:?--name needs a name or address}"; shift 2 ;;
        --no-nginx) NGINX=no; shift ;;
        -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
        *) echo "Unknown option: $1" >&2; exit 1 ;;
    esac
done
say() { printf '\n== %s\n' "$1"; }
fail() { echo "$1" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || fail "Run this with sudo."
WAR="$ROOT/target/navnotam.war"
[ -f "$WAR" ] || fail "target/navnotam.war is missing. Build it first: sh build.sh"
[ -z "$GEOSERVER_ZIP" ] || [ -f "$GEOSERVER_ZIP" ] || fail "$GEOSERVER_ZIP does not exist."
case "$NAME" in *[!A-Za-z0-9.:-]*) fail "--name may hold only letters, digits, dots, colons and hyphens." ;; esac

. "$ROOT/scripts/services.sh"
# An installation that is there already keeps its own services.ini.
INI="$APP/services.ini"
[ -f "$INI" ] || INI="$ROOT/services.ini"
nav_services "$INI"

# ---- 1. Programs ----
say "Programs"
missing=""
need() { dpkg -s "$1" >/dev/null 2>&1 || missing="$missing $1"; }
java_major() { java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = \([0-9]*\).*/\1/p'; }
if ! command -v java >/dev/null 2>&1 || [ "$(java_major)" -lt 17 ]; then
    if apt-cache show openjdk-21-jre-headless >/dev/null 2>&1; then missing="$missing openjdk-21-jre-headless"; else missing="$missing openjdk-17-jre-headless"; fi
fi
need curl
need unzip
need openssl
# Text drawn by GeoServer and in PDFs.
need fontconfig
need fonts-dejavu-core
if nav_is_here "$POSTGRES_HOST"; then
    need postgresql
    need postgresql-contrib
    ls /usr/share/postgresql/*/extension/postgis.control >/dev/null 2>&1 || missing="$missing postgis postgresql-postgis"
fi
[ "$NGINX" = no ] || need nginx
if [ -n "$missing" ]; then
    echo "Installing:$missing"
    apt-get update -q
    # shellcheck disable=SC2086  # a list of packages
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q $missing
else
    echo "All there."
fi

# ---- 2. Account, folders, passwords ----
say "Account and passwords"
id navnotam >/dev/null 2>&1 || useradd --system --home "$APP" --shell /usr/sbin/nologin navnotam
install -d -o navnotam -g navnotam -m 750 "$APP" "$APP/warning-files" "$APP/maps" "$APP/maps/terrain" "$APP/inbox" "$APP/weather"
install -d -o root -g navnotam -m 750 "$CONF"
secret() { openssl rand -hex 24; }
if [ ! -f "$ENVFILE" ]; then
    umask 077
    {
        echo "# Passwords of the NAVAREA / NOTAM Visualizer, made by install-ubuntu.sh. Addresses and ports are in $APP/services.ini."
        echo "DB_PASSWORD=$(secret)"
        echo "GEOSERVER_USER=admin"
        echo "GEOSERVER_PASSWORD=$(secret)"
        echo "GEOSERVER_DB_USER=navnotam_gis"
        echo "GEOSERVER_DB_PASSWORD=$(secret)"
        echo "# The first administrator's one-time password is shown at the end of the installation."
        echo "INITIAL_PASSWORD_FILE=$APP/initial-admin-password.txt"
    } > "$ENVFILE"
    umask 022
    echo "New passwords in $ENVFILE"
fi
chown root:navnotam "$ENVFILE"
chmod 640 "$ENVFILE"
env_value() { sed -n "s/^$1=//p" "$ENVFILE" | tail -1; }

# ---- 3. The application ----
say "Application in $APP"
systemctl stop navnotam 2>/dev/null || true
install -o navnotam -g navnotam -m 640 "$WAR" "$APP/navnotam.war"
first_time=yes
[ ! -f "$APP/services.ini" ] || first_time=no
for file in services.ini devices.ini; do
    # Settings already changed on this server are kept; the delivered file is put beside them.
    if [ ! -f "$APP/$file" ]; then
        tr -d '\r' < "$ROOT/$file" | sed 's#\\#/#g' > "$APP/$file"
    elif ! tr -d '\r' < "$ROOT/$file" | sed 's#\\#/#g' | cmp -s - "$APP/$file"; then
        tr -d '\r' < "$ROOT/$file" | sed 's#\\#/#g' > "$APP/$file.new"
    fi
    chown root:navnotam "$APP/$file"
    chmod 640 "$APP/$file"
done
install -d -m 755 "$APP/scripts" "$APP/deploy"
for file in scripts/services.sh scripts/backup.sh deploy/apply-services.sh deploy/nginx-navnotam.conf; do
    tr -d '\r' < "$ROOT/$file" > "$APP/$file"
done
if [ -n "$GEOSERVER_ZIP" ]; then
    [ -d "$APP/geoserver" ] && fail "$APP/geoserver is there already. To replace it, move it away first (its data_dir holds its settings)."
    install -d -o navnotam -g navnotam -m 750 "$APP/geoserver"
    unzip -q "$GEOSERVER_ZIP" -d "$APP/geoserver"
    # Some releases have everything inside one more folder.
    if [ ! -f "$APP/geoserver/start.jar" ]; then
        inner="$(dirname "$(find "$APP/geoserver" -maxdepth 2 -name start.jar | head -1)")"
        [ -f "$inner/start.jar" ] || fail "$GEOSERVER_ZIP is not GeoServer's platform independent binary (no start.jar in it)."
        find "$inner" -mindepth 1 -maxdepth 1 -exec mv -t "$APP/geoserver" {} +
        rmdir "$inner"
    fi
    chown -R navnotam:navnotam "$APP/geoserver"
fi
if [ "$first_time" = yes ] && nav_is_here "$POSTGRES_HOST"; then
    # Ubuntu's PostgreSQL stays on the port it has (other programs may use it); services.ini takes that port over.
    port="$(pg_lsclusters -h | awk 'NR == 1 { print $3 }')"
    [ -z "$port" ] || sed -i "s/^[[:space:]]*POSTGRES_PORT[[:space:]]*=.*/POSTGRES_PORT=$port/" "$APP/services.ini"
fi
[ -z "$NAME" ] || printf '%s\n' "$NAME" > "$CONF/name"
if [ "$NGINX" = yes ]; then
    sed -i 's/^[[:space:]]*APP_BEHIND_PROXY[[:space:]]*=.*/APP_BEHIND_PROXY=yes/' "$APP/services.ini"
fi

# ---- 4. Services ----
say "Services"
tr -d '\r' < "$ROOT/deploy/navnotam.service" > /etc/systemd/system/navnotam.service
[ ! -d "$APP/geoserver" ] || tr -d '\r' < "$ROOT/deploy/navnotam-geoserver.service" > /etc/systemd/system/navnotam-geoserver.service
if [ "$NGINX" = yes ]; then
    install -d -o root -g root -m 750 "$CONF/tls"
    if [ ! -f "$CONF/tls/cert.pem" ]; then
        [ -n "$NAME" ] || NAME="$(hostname -I | awk '{ print $1 }')"
        case "$NAME" in *[!0-9.]*) kind=DNS ;; *) kind=IP ;; esac
        openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 1095 -subj "/CN=$NAME" \
            -addext "subjectAltName=$kind:$NAME,DNS:localhost" -keyout "$CONF/tls/key.pem" -out "$CONF/tls/cert.pem" 2>/dev/null
        chmod 600 "$CONF/tls/key.pem"
        echo "Made a certificate for $NAME. To use your own, put it in $CONF/tls/cert.pem and key.pem and run: systemctl reload nginx"
    fi
fi
# The database, the ports and nginx follow services.ini; the same step is used after editing it.
sh "$APP/deploy/apply-services.sh"
systemctl enable -q navnotam
[ ! -d "$APP/geoserver" ] || systemctl enable -q navnotam-geoserver

# ---- 5. Result ----
say "Result"
nav_services "$APP/services.ini"
ok=no
i=0
while [ $i -lt 60 ]; do
    if curl -fsk "$APP_SCHEME://127.0.0.1:$APP_PORT/navnotam/api/health" >/dev/null 2>&1; then ok=yes; break; fi
    i=$((i + 1))
    sleep 2
done
[ "$ok" = yes ] || fail "The application does not answer yet. See: journalctl -u navnotam -n 50"
[ -n "$NAME" ] || NAME="$(hostname -I | awk '{ print $1 }')"
if [ "$NGINX" = yes ]; then echo "Running at https://$NAME/navnotam/"; else echo "Running at $APP_SCHEME://$NAME:$APP_PORT/navnotam/ (APP_HOST=$APP_HOST)"; fi
if [ -f "$APP/initial-admin-password.txt" ]; then cat "$APP/initial-admin-password.txt"; fi
[ ! -f "$APP/services.ini.new" ] || echo "This version's services.ini is in $APP/services.ini.new; yours was kept."
echo "Maps go to $APP/maps (owner navnotam). Daily backup, as root's cron job:  15 2 * * *  sh $APP/scripts/backup.sh /var/backups/navnotam"
