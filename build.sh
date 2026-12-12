#!/usr/bin/env sh
# Builds target/navnotam.war on Linux (or macOS). Tests run by default.
#   sh build.sh              build and test
#   sh build.sh --skip-tests build only
# Needs a JDK 17 or newer (java and javac on the PATH, or JAVA_HOME set). Maven is downloaded by ./mvnw.
set -eu
cd "$(dirname "$0")"

if ! command -v java >/dev/null 2>&1 && [ -z "${JAVA_HOME:-}" ]; then
    echo "A JDK 17 or newer is needed. Install it, for example: sudo apt install openjdk-17-jdk" >&2
    exit 1
fi

ARGS="-B clean package"
if [ "${1:-}" = "--skip-tests" ]; then
    ARGS="$ARGS -DskipTests"
fi
sh ./mvnw $ARGS
echo "Built target/navnotam.war"
