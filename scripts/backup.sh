#!/usr/bin/env sh
# Backs up the database and the kept original files on Linux, keeping the 14 most recent backups.
#   sh scripts/backup.sh [target-folder]
# Run it daily from cron or a systemd timer, for example:  15 2 * * *  sh /opt/navnotam/scripts/backup.sh /var/backups/navnotam
#
# The database address comes from services.ini, the password from the environment, ~/.config/navnotam/navnotam.env or
# /etc/navnotam/navnotam.env, like for the application. DB_URL, when set, wins.
# Restore:  pg_restore -d navnotam --clean --if-exists <file>.dump   and unpack the matching warning-files archive.
# A backup holds account password hashes and the security log: keep it readable by administrators only.
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TARGET="${1:-$ROOT/backups}"
for env in "${NAVNOTAM_ENV:-}" "${XDG_CONFIG_HOME:-$HOME/.config}/navnotam/navnotam.env" /etc/navnotam/navnotam.env; do
    [ -n "$env" ] || continue
    if [ -f "$env" ]; then set -a; . "$env"; set +a; break; fi
done
: "${DB_PASSWORD:?DB_PASSWORD is not set}"
. "$ROOT/scripts/services.sh"
nav_services "$ROOT/services.ini"
URL="${DB_URL:-jdbc:postgresql://$POSTGRES_HOST:$POSTGRES_PORT/$POSTGRES_DATABASE}"
HOSTPORT="$(echo "$URL" | sed -E 's#^jdbc:postgresql://([^/]+)/.*#\1#')"
DB="$(echo "$URL" | sed -E 's#^jdbc:postgresql://[^/]+/([^?]+).*#\1#')"
HOST="${HOSTPORT%%:*}"
PORT="$(echo "$HOSTPORT" | grep -q : && echo "${HOSTPORT##*:}" || echo 5432)"

umask 077
mkdir -p "$TARGET"
STAMP="$(date +%Y%m%d-%H%M%S)"
PGPASSWORD="$DB_PASSWORD" pg_dump -h "$HOST" -p "$PORT" -U "${DB_USER:-$POSTGRES_USER}" -d "$DB" -Fc -f "$TARGET/navnotam-$STAMP.dump"

ORIGINALS="${ARCHIVE_DIR:-${APP_HOME:-$ROOT}/warning-files}"
if [ -d "$ORIGINALS" ]; then
    tar -czf "$TARGET/warning-files-$STAMP.tar.gz" -C "$(dirname "$ORIGINALS")" "$(basename "$ORIGINALS")"
fi

# Keep the 14 newest of each kind.
for pattern in 'navnotam-*.dump' 'warning-files-*.tar.gz'; do
    ls -1t "$TARGET"/$pattern 2>/dev/null | tail -n +15 | while read -r old; do rm -f "$old"; done
done
echo "Backup written to $TARGET ($STAMP)"
