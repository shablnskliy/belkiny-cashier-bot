#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd -- "$ROOT"
if [[ ! -f config.properties ]]; then
  (umask 077; cp config.example.properties config.properties)
  echo 'Created config.properties. Set bot.token, admin.ids and cashier.ids, then run again.' >&2
  exit 1
fi
[[ -f build/cashier-bot-server.jar ]] || { echo 'Run bash build.sh first.' >&2; exit 1; }
JAVA=java
if [[ -n "${JAVA_HOME:-}" ]]; then JAVA="$JAVA_HOME/bin/java"; fi
SEP=:
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=';' ;; esac
exec "$JAVA" -cp "build/cashier-bot-server.jar${SEP}lib/*" Main
