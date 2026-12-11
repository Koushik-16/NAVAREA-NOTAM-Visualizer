#!/usr/bin/env sh
# Builds target/navnotam.war on Linux (or macOS). Tests run by default.
#   sh build.sh              build and test
#   sh build.sh --skip-tests build only
# Needs Java 21 or Java 25 (java and javac on the PATH, or JAVA_HOME set). Maven is downloaded by ./mvnw.
set -eu
cd "$(dirname "$0")"

if ! command -v java >/dev/null 2>&1 && [ -z "${JAVA_HOME:-}" ]; then
    echo "Java 21 or Java 25 is needed. Install it, for example: sudo apt install openjdk-21-jdk" >&2
    exit 1
fi

ARGS="-B clean package"
if [ "${1:-}" = "--skip-tests" ]; then
    ARGS="$ARGS -DskipTests"
fi
sh ./mvnw $ARGS
echo "Built target/navnotam.war"
