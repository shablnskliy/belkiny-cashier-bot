#!/usr/bin/env bash
# Java 21 server build. Uses the dependencies already committed in lib/.
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd -- "$ROOT"
if [[ -n "${JAVA_HOME:-}" ]]; then
  JAVA="$JAVA_HOME/bin/java"
  JAVAC="$JAVA_HOME/bin/javac"
  JAR="$JAVA_HOME/bin/jar"
else
  JAVA=java
  JAVAC=javac
  JAR=jar
fi
for tool in "$JAVA" "$JAVAC" "$JAR"; do
  command -v "$tool" >/dev/null || { echo "Missing JDK tool: $tool. Install JDK 21+." >&2; exit 1; }
done
for dep in sqlite-jdbc-3.46.1.0.jar slf4j-api-2.0.16.jar slf4j-nop-2.0.16.jar; do
  [[ -s "lib/$dep" ]] || { echo "Missing lib/$dep. Download the complete repository." >&2; exit 1; }
done
SEP=:
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=';' ;; esac
mkdir -p build
WORK=$(mktemp -d "$ROOT/build/server-build.XXXXXXXX")
cleanup() {
  case "$WORK" in "$ROOT"/build/server-build.*) rm -rf -- "$WORK" ;; esac
}
trap cleanup EXIT
mkdir -p "$WORK/classes" "$WORK/tests"
"$JAVAC" --release 21 -encoding UTF-8 -cp 'lib/*' -d "$WORK/classes" src/*.java
"$JAVAC" --release 21 -encoding UTF-8 -cp "$WORK/classes${SEP}lib/*" -d "$WORK/tests" tests/StoreTest.java
"$JAVA" -ea -cp "$WORK/tests${SEP}$WORK/classes${SEP}lib/*" StoreTest
"$JAR" --create --file "$WORK/cashier-bot-server.jar" --main-class Main -C "$WORK/classes" .
mv -f -- "$WORK/cashier-bot-server.jar" build/cashier-bot-server.jar
echo 'Built: build/cashier-bot-server.jar'
echo 'Run: bash start.sh'
