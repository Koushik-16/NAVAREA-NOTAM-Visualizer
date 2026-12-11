#!/usr/bin/env sh
# Starts the application on Linux in the foreground, restarting it if it stops unexpectedly.
# For a server, prefer the systemd service in deploy/navnotam.service, which does the same and starts at boot.
#
#   sh start.sh
#
# Settings come from the environment, or from a navnotam.env file OUTSIDE the project folder (see
# deploy/navnotam.env.example): $NAVNOTAM_ENV if set, else ~/.config/navnotam/navnotam.env, else
# /etc/navnotam/navnotam.env. DB_PASSWORD and GEOSERVER_PASSWORD have no defaults on purpose.
# Java 21 or Java 25: JAVA_HOME, or java on the PATH.
set -eu
ROOT="$(cd "$(dirname "$0")" && pwd)"
WAR="$ROOT/target/navnotam.war"
USER_ENV="${XDG_CONFIG_HOME:-$HOME/.config}/navnotam/navnotam.env"

# Passwords are never kept in the project folder: a file left there by an earlier version is moved out.
if [ -f "$ROOT/navnotam.env" ]; then
    mkdir -p "$(dirname "$USER_ENV")" && chmod 700 "$(dirname "$USER_ENV")"
    if [ ! -f "$USER_ENV" ]; then
        mv "$ROOT/navnotam.env" "$USER_ENV"
        echo "Moved navnotam.env out of the project folder, to $USER_ENV"
    else
        rm -f "$ROOT/navnotam.env"
        echo "Removed navnotam.env from the project folder; $USER_ENV is used."
    fi
fi
for env in "${NAVNOTAM_ENV:-}" "$USER_ENV" /etc/navnotam/navnotam.env; do
    if [ -n "$env" ] && [ -f "$env" ]; then
        # The file holds passwords: it must be readable by this account only.
        chmod 600 "$env" 2>/dev/null || true
        set -a
        . "$env"
        set +a
        break
    fi
done
if [ ! -f "$WAR" ]; then
    sh "$ROOT/build.sh" --skip-tests
fi
: "${DB_PASSWORD:?Set DB_PASSWORD, for example in $USER_ENV}"
export APP_HOME="${APP_HOME:-$ROOT}"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVA_MAJOR="$("$JAVA" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = \([0-9]*\).*/\1/p')"
if [ -z "$JAVA_MAJOR" ] || [ "$JAVA_MAJOR" -lt 21 ]; then
    echo "Java 21 or Java 25 is needed (found ${JAVA_MAJOR:-none}). Set JAVA_HOME." >&2
    exit 1
fi
# The application's port: SERVER_PORT if set, else APP_PORT from ports.ini in this folder.
if [ -z "${SERVER_PORT:-}" ] && [ -f "$ROOT/ports.ini" ]; then
    SERVER_PORT="$(sed -n 's/^[[:space:]]*APP_PORT[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$ROOT/ports.ini" | tail -1)"
    [ -n "$SERVER_PORT" ] && export SERVER_PORT
fi
PORT="${SERVER_PORT:-8095}"
URL="http://localhost:$PORT${CONTEXT_PATH:-/navnotam}/"

cd "$ROOT"
restarts=0
child=0
trap 'if [ "$child" -ne 0 ]; then kill "$child" 2>/dev/null; wait "$child" 2>/dev/null; fi; exit 0' INT TERM
while :; do
    "$JAVA" -Xms256m -Xmx${JAVA_MAX_HEAP:-1g} -jar "$WAR" &
    child=$!
    # Say where it is once it answers, or that it is still waiting for the database.
    i=0
    while [ $i -lt 60 ] && kill -0 "$child" 2>/dev/null; do
        if command -v curl >/dev/null 2>&1 && curl -fs "${URL}api/health" >/dev/null 2>&1; then
            echo "Running at $URL  (Ctrl+C to stop)"
            break
        fi
        i=$((i + 1))
        sleep 2
    done
    set +e
    wait "$child"
    code=$?
    set -e
    child=0
    if [ "$code" -eq 0 ] || [ "$restarts" -ge 5 ]; then
        exit "$code"
    fi
    restarts=$((restarts + 1))
    echo "The application stopped unexpectedly (exit code $code). Restarting in 5 seconds, attempt $restarts of 5."
    sleep 5
done
