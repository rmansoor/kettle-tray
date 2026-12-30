#!/bin/bash
# Tray dispatch load test (CWDI-192): starts Tray and several Carte workers on this machine, runs loadtest.py,
# then stops everything it started. See loadtest/README.md.
#
#   KETTLE_DIR=~/src/pentaho-kettle loadtest/run.sh /tmp/tray-loadtest
#
# KETTLE_DIR: a pentaho-kettle 10.1 checkout with the Tray plugin (CWDI-189 or later), built: engine and core
#   target/classes, and plugins/tray/assemblies/plugin/target/pentaho-tray-plugin-*.zip.
# WORKER_SLOTS: one number per worker (default "2 3 4 6"). Extra arguments go to loadtest.py.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(dirname "$HERE")"
WORK="${1:?usage: run.sh <work dir> [loadtest.py options]}"
shift
KETTLE_DIR="${KETTLE_DIR:?set KETTLE_DIR to a built pentaho-kettle 10.1 checkout with the Tray plugin}"
WORKER_SLOTS="${WORKER_SLOTS:-2 3 4 6}"
JAVA="${JAVA:-$(/usr/libexec/java_home -v 21 2>/dev/null || dirname "$(dirname "$(command -v java)")")/bin/java}"
TRAY_PORT="${TRAY_PORT:-8570}"
FIRST_CARTE_PORT="${FIRST_CARTE_PORT:-8681}"
HEARTBEAT="${HEARTBEAT:-5}"
# CWDI-463: run Tray on PostgreSQL instead of in-memory H2. The password comes from TRAY_DB_PASSWORD and reaches Tray
# as SPRING_DATASOURCE_PASSWORD, never on its command line.
TRAY_DB_URL="${TRAY_DB_URL:-jdbc:h2:mem:loadtest;DB_CLOSE_DELAY=-1}"
TRAY_DB_USER="${TRAY_DB_USER:-}"
ADMIN_TOKEN=loadtest-admin-token-0000
SUBMIT_TOKEN=loadtest-submit-token-0000
REG_TOKEN=loadtest-registration-token

mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd)"
PIDS=()
cleanup() {
  for pid in "${PIDS[@]:-}"; do [ -n "$pid" ] && kill "$pid" 2>/dev/null || true; done
  for pid in "${PIDS[@]:-}"; do [ -n "$pid" ] && wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT INT TERM

for p in "$TRAY_PORT" $(seq "$FIRST_CARTE_PORT" $((FIRST_CARTE_PORT + $(wc -w <<<"$WORKER_SLOTS") - 1))); do
  if lsof -nP -iTCP:"$p" -sTCP:LISTEN >/dev/null 2>&1; then echo "port $p is in use" >&2; exit 1; fi
done

# Tray.
TRAY_JAR=$(ls "$REPO"/server/target/tray-server-*.jar 2>/dev/null | grep -v plain | head -1 || true)
if [ -z "$TRAY_JAR" ]; then
  (cd "$REPO" && mvn -q -f server/pom.xml -DskipTests package)
  TRAY_JAR=$(ls "$REPO"/server/target/tray-server-*.jar | grep -v plain | head -1)
fi
DB_ARGS=(--spring.datasource.url="$TRAY_DB_URL")
[ -n "$TRAY_DB_USER" ] && DB_ARGS+=(--spring.datasource.username="$TRAY_DB_USER")
SPRING_DATASOURCE_PASSWORD="${TRAY_DB_PASSWORD:-}" \
"$JAVA" -jar "$TRAY_JAR" --server.port="$TRAY_PORT" "${DB_ARGS[@]}" \
  --tray.mode=evaluation --server.address=127.0.0.1 \
  --tray.dev-mode=true --tray.registration-token="$REG_TOKEN" --tray.admin-token="$ADMIN_TOKEN" \
  --tray.submit-token="$SUBMIT_TOKEN" --tray.heartbeat-seconds="$HEARTBEAT" \
  --tray.carte.username=cluster --tray.carte.password=cluster \
  --tray.sources.allowed.default="file:$WORK" \
  --tray.workers.allowed-cidrs=127.0.0.0/8 --tray.carte.allow-http=true >"$WORK/tray.log" 2>&1 &
PIDS+=($!)
until grep -q 'Started TrayServerApplication' "$WORK/tray.log"; do
  kill -0 "${PIDS[0]}" 2>/dev/null || { echo "Tray didn't start; see $WORK/tray.log" >&2; exit 1; }
  sleep 1
done
echo "Tray on :$TRAY_PORT"

# Carte workers: one plugin folder and classpath shared, a KETTLE_HOME each (each keeps its own worker secret).
ZIP=$(ls "$KETTLE_DIR"/plugins/tray/assemblies/plugin/target/pentaho-tray-plugin-*.zip | head -1)
rm -rf "$WORK/plugins" && mkdir -p "$WORK/plugins" && (cd "$WORK/plugins" && unzip -q "$ZIP")
CP_FILE="$WORK/engine.cp"
[ -s "$CP_FILE" ] || mvn -q -o -f "$KETTLE_DIR/engine/pom.xml" dependency:build-classpath -Dmdep.outputFile="$CP_FILE"
CP="$KETTLE_DIR/engine/target/classes:$KETTLE_DIR/core/target/classes:$(cat "$CP_FILE")"
OPENS=""
for p in java.base/java.lang java.base/java.lang.reflect java.base/java.io java.base/java.net java.base/java.nio \
  java.base/java.math java.base/java.security java.base/java.util java.base/sun.nio.ch java.base/sun.net.www.protocol.jar \
  java.base/sun.net.www.protocol.file java.base/sun.net.www.protocol.http java.base/sun.net.www.protocol.https \
  java.management/javax.management java.naming/com.sun.jndi.ldap; do OPENS="$OPENS --add-opens=$p=ALL-UNNAMED"; done
LICENSE="$KETTLE_DIR/license/src/test/resources/org/pentaho/di/license/dev-unbound.helixact"

port=$FIRST_CARTE_PORT
n=0
for slots in $WORKER_SLOTS; do
  n=$((n + 1))
  id="loadtest-w$n"
  dir="$WORK/$id"
  mkdir -p "$dir/home/.kettle" "$dir/run/pwd"
  cp "$KETTLE_DIR/assemblies/static/src/main/resources/pwd/kettle.pwd" "$dir/run/pwd/"
  (
    cd "$dir/run"
    export KETTLE_HOME="$dir/home" TRAY_ENABLED=true TRAY_URL="http://127.0.0.1:$TRAY_PORT" TRAY_TOKEN="$REG_TOKEN" \
      TRAY_WORKER_ID="$id" TRAY_ADVERTISED_URL="http://127.0.0.1:$port" TRAY_SLOTS="$slots" \
      TRAY_LABELS="loadtest=yes" TRAY_HEARTBEAT_SECONDS="$HEARTBEAT"
    # shellcheck disable=SC2086
    exec "$JAVA" $OPENS -Xmx512m -Djava.locale.providers=COMPAT,SPI -DKETTLE_PLUGIN_BASE_FOLDERS="$WORK/plugins" \
      ${LICENSE:+-Dhelix.license.file="$LICENSE"} -cp "$CP" org.pentaho.di.www.Carte 127.0.0.1 "$port"
  ) >"$dir/carte.log" 2>&1 &
  PIDS+=($!)
  echo "Carte $id on :$port with $slots slots"
  port=$((port + 1))
done

cp "$HERE/sleep.kjb" "$WORK/sleep.kjb"
set +e
python3 "$HERE/loadtest.py" --tray "http://127.0.0.1:$TRAY_PORT" --admin-token "$ADMIN_TOKEN" \
  --submit-token "$SUBMIT_TOKEN" --job "$WORK/sleep.kjb" --workers "$n" --tray-log "$WORK/tray.log" \
  --out "$WORK/report" "$@"
status=$?
echo "report: $WORK/report/report.md"
exit $status
