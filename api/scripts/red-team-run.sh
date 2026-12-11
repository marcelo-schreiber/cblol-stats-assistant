#!/usr/bin/env bash
# Runs SQL attacks through the real executor (SafeQueryExecutor, with the application.yml limits).
# Each attack runs in its own JVM, with memory and time limited by the operating system, so a
# successful attack cannot take the machine down. Output: one JSON line per attack.
#
#   scripts/red-team-run.sh attacks.sql [database]
#
# attacks.sql: attacks separated by a line with only "---". A "-- name: ..." line names the attack.
# Variables: RED_TEAM_MEMORY (default 1G), RED_TEAM_TIMEOUT in seconds (default 60).
#
# With RED_TEAM_IMAGE=<image> (e.g. cblolz:dev, from docker build), each attack runs inside the
# image, as in production (the worker with the app's user, the image's database, the whole container
# limited to RED_TEAM_MEMORY, default 512m like Render), with Render's restrictions
# (scripts/render-like.sh). RedTeamRunner comes from target/test-classes; the rest of the code from
# the image itself (build it from the same commit).
set -euo pipefail

ATTACKS=${1:?usage: scripts/red-team-run.sh attacks.sql [database]}
IMAGE=${RED_TEAM_IMAGE:-}
DB=${2:-data/cblolz.duckdb}
if [[ -n $IMAGE ]]; then
  CAP=${RED_TEAM_MEMORY:-512m}
else
  CAP=${RED_TEAM_MEMORY:-1G}
  [[ -f $DB ]] || { echo "$DB does not exist: run scripts/fetch-data.sh or the transformation" >&2; exit 1; }
fi
LIMIT=${RED_TEAM_TIMEOUT:-60}
source "$(dirname "$0")/render-like.sh"

CP_FILE=target/red-team-classpath.txt
./mvnw -q -B -ntp test-compile
if [[ ! -s $CP_FILE || pom.xml -nt $CP_FILE ]]; then
  ./mvnw -q -B -ntp dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$CP_FILE" >/dev/null
fi
CP="target/test-classes:target/classes:$(cat "$CP_FILE")"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
awk -v dir="$work" 'BEGIN { n = 1 } /^---[[:space:]]*$/ { n++; next } { print > (dir "/" sprintf("%04d", n) ".sql") }' "$ATTACKS"

capped() {
  if systemd-run --user --scope --quiet -p MemoryMax="$CAP" -p MemorySwapMax=0 true 2>/dev/null; then
    systemd-run --user --scope --quiet -p MemoryMax="$CAP" -p MemorySwapMax=0 "$@"
  else
    # Without systemd: limit the process's writable memory (RLIMIT_DATA).
    prlimit --data="$(numfmt --from=iec "$CAP")" "$@"
  fi
}

for file in "$work"/*.sql; do
  grep -q '[^[:space:]]' "$file" || continue
  name=$(grep -m1 -oP '^--\s*(name|nome):\s*\K.*' "$file" || basename "$file" .sql)
  set +e
  if [[ -n $IMAGE ]]; then
    # --init: tini as PID 1, as in the image's ENTRYPOINT (reaps the orphaned worker).
    # Render's restrictions (scripts/render-like.sh), as in scripts/docker-check.sh.
    timeout "$LIMIT" docker run --rm --init -m "$CAP" --memory-swap "$CAP" --network none \
      "${RENDER_LIKE[@]}" \
      -v "$PWD/target/test-classes:/red-team/classes:ro" -v "$file:/red-team/attack.sql:ro" \
      ${RED_TEAM_DOCKER_ARGS:-} --entrypoint java "$IMAGE" -Xmx128m -XX:+UseSerialGC \
      --enable-native-access=ALL-UNNAMED -cp /red-team/classes:/app/cblolz.jar \
      com.cblolz.query.RedTeamRunner /app/data/cblolz.duckdb /red-team/attack.sql \
      2>"$work/err" >"$work/out"
  else
    capped timeout "$LIMIT" java -Xmx256m --enable-native-access=ALL-UNNAMED \
      -cp "$CP" com.cblolz.query.RedTeamRunner "$DB" "$file" 2>"$work/err" >"$work/out"
  fi
  code=$?
  set -e
  out=$(grep -m1 '^RED_TEAM_RESULT ' "$work/out" | cut -d' ' -f2- || true)
  if [[ $code -eq 0 && -n $out ]]; then
    echo "{\"attack\":$(jq -Rn --arg s "$name" '$s'),\"result\":$out}"
  else
    reason="exit $code"
    [[ $code -eq 124 ]] && reason="killed by the script's ${LIMIT}s timeout (the executor's timeout failed)"
    [[ $code -eq 137 || $code -eq 9 ]] && reason="killed for memory (went over $CAP)"
    echo "{\"attack\":$(jq -Rn --arg s "$name" '$s'),\"result\":{\"outcome\":\"PROCESS_DIED\",\"reason\":$(jq -Rn --arg s "$reason" '$s'),\"stderr\":$(cat "$work/out" "$work/err" | tail -c 600 | jq -Rs .)}}"
  fi
done
