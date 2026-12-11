#!/usr/bin/env bash
# Checks a cblolz image as it runs in production, with Render's restrictions
# (scripts/render-like.sh: the same as there, or looser where they cannot be copied for sure; never
# stricter), 512 MB, a fake key and the LLM pointed at a dead port (nothing goes out to the
# internet). Tests the isolation of the worker (which shares the app's user), the key out of its
# reach, the replacement of a dead worker, the API and memory. Exits with an error if anything fails.
#
#   docker build -t cblolz:dev --build-context release=dist .
#   scripts/docker-check.sh cblolz:dev
#
# Variables: CHECK_MEMORY (default 512m), CHECK_CPUS (empty = no limit; 0.1 mimics Render free).
set -euo pipefail
export LC_ALL=C
source "$(dirname "$0")/render-like.sh"

IMAGE=${1:?usage: scripts/docker-check.sh <image>}
MEMORY=${CHECK_MEMORY:-512m}
CANARY="cblolz-canary-$RANDOM$RANDOM"
NAME="cblolz-check-$$"
failures=0

ok() { echo "  ok    $*"; }
fail() { echo "  FAIL  $*"; failures=$((failures + 1)); }
check() { local label=$1; shift; if "$@" >/dev/null 2>&1; then ok "$label"; else fail "$label"; fi; }
refused() { local label=$1; shift; if "$@" >/dev/null 2>&1; then fail "$label"; else ok "$label"; fi; }
in_app() { docker exec -u cblolz "$NAME" "$@"; }
# The image (JRE 25) has neither curl nor wget: requests use bash's /dev/tcp, a minimal HTTP/1.0
# client. Prints the body and, at the end, " HTTP<code>"; fails if it cannot connect.
# shellcheck disable=SC2016
HTTP_CLIENT='
exec 3<>/dev/tcp/127.0.0.1/8080 || exit 7
method=$1 path=$2 body=${3-}
if [[ -n $body ]]; then
  printf "%s %s HTTP/1.0\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: %s\r\n\r\n%s" \
    "$method" "$path" "${#body}" "$body" >&3
else
  printf "%s %s HTTP/1.0\r\nHost: localhost\r\n\r\n" "$method" "$path" >&3
fi
response=$(timeout 30 cat <&3)
code=$(head -n 1 <<<"$response" | cut -d " " -f 2)
printf "%s HTTP%s\n" "${response#*$'"'"'\r\n\r\n'"'"'}" "$code"
'
http() { in_app bash -c "$HTTP_CLIENT" _ "$@"; }
# Only opens a TCP connection (without creating a process, which the sandbox also blocks).
CONNECT_API='exec 3<>/dev/tcp/127.0.0.1/8080'
# The docker exec root is only for observing (/proc/<pid>/status, ps), never as an attack.
as_root() { docker exec -u 0 "$NAME" "$@"; }
# A process with the worker's credentials (the app's user, no capabilities): mimics native code
# running inside it after a DuckDB flaw. Without the sandbox, to prove the key stays protected even
# if the filter failed.
as_worker() { docker exec -u cblolz:cblolz "$NAME" "$@"; }
# The same, under the seccomp filter the real worker runs with.
SANDBOX=/usr/local/bin/cblolz-sandbox
in_sandbox() { docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- "$@"; }
status() { as_root grep -E "^$2:" "/proc/$1/status" | cut -f2- | tr -s '\t ' ' '; }
worker_pid() { as_root pgrep -f '^/opt/java/openjdk/bin/java .*QueryWorker' || true; }
# Non-dumpable: the kernel hands the process's /proc to root, and no other process of the same user
# opens its environment or memory.
non_dumpable() { test "$(as_root stat -c %u "/proc/$1/environ")" = 0; }
# Whether the worker can find the key in the environment of process $1. (docker exec itself gets the
# container's original environment, key included; what matters is the target process's /proc.)
worker_sees_key() {
  as_worker cat "/proc/$1/environ" 2>/dev/null | tr '\0' '\n' | grep -q "$CANARY"
}
wait_ready() {
  local before=${1:-0}
  for _ in $(seq 1 "${2:-60}"); do
    [[ $(docker logs "$NAME" 2>&1 | grep -c 'Query worker .* ready in') -gt $before ]] && return 0
    sleep 1
  done
  return 1
}

trap 'docker rm -f "$NAME" >/dev/null 2>&1 || true' EXIT
cpus=()
[[ -n ${CHECK_CPUS:-} ]] && cpus=(--cpus "$CHECK_CPUS")
start=$(date +%s.%N)
docker run -d --name "$NAME" -m "$MEMORY" --memory-swap "$MEMORY" "${cpus[@]}" \
  "${RENDER_LIKE[@]}" \
  -e EMPIRIOLABS_API_KEY="$CANARY" -e LLM_BASE_URL=http://127.0.0.1:9 "$IMAGE" >/dev/null

echo "Startup"
if wait_ready 0 120; then
  ok "worker ready in $(awk -v a="$start" -v b="$(date +%s.%N)" 'BEGIN { printf "%.1f", b - a }') s since docker run"
else
  fail "worker did not become ready"; docker logs "$NAME" 2>&1 | tail -30; exit 1
fi
for _ in $(seq 1 30); do
  http GET /actuator/health 2>/dev/null | grep -q 'UP.* HTTP200' && break
  sleep 1
done
health=$(http GET /actuator/health || true)
check "health UP" grep -q 'UP.* HTTP200' <<<"$health"

# The app is the java child of tini (PID 1); the worker is the java child of the app.
APP=$(as_root pgrep -P 1 -x java)
WORKER=$(worker_pid)
echo "Processes (app $APP, worker $WORKER)"
check "PID 1 is tini" sh -c "docker exec $NAME cat /proc/1/cmdline | tr '\0' ' ' | grep -q '^/usr/bin/tini'"
check "app as cblolz (10001)" test "$(status "$APP" Uid)" = "10001 10001 10001 10001"
check "worker as cblolz, child of the app" test "$(status "$WORKER" Uid) $(status "$WORKER" PPid)" = "10001 10001 10001 10001 $APP"
for pid in "$APP" "$WORKER"; do
  for cap in CapInh CapPrm CapEff CapAmb; do
    check "$cap empty ($pid)" test "$(status "$pid" "$cap")" = "0000000000000000"
  done
  check "CapBnd same as Render ($pid)" test "$(status "$pid" CapBnd)" = "$RENDER_CAP_BND"
  check "no_new_privs as on Render ($pid)" test "$(status "$pid" NoNewPrivs)" = "1"
done
check "app without seccomp, as on Render" test "$(status "$APP" Seccomp)" = "0"
check "worker under the cblolz-sandbox seccomp filter" test "$(status "$WORKER" Seccomp)" = "2"
check "log says the worker runs with seccomp" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Query worker .* ready in .* seccomp true'"
check "worker with a 256 MB RLIMIT_DATA" sh -c \
  "docker exec -u 0 $NAME grep -E 'Max data size +268435456 +268435456' /proc/$WORKER/limits"
# A class archive (AppCDS) that does not match the JVM or the jars is silently ignored. The /proc of
# the app and the worker is closed even to the container's root (non-dumpable, no CAP_SYS_PTRACE):
# each one reads its own /proc/self/maps and logs what it mapped (so it can be checked on Render too).
check "app uses the AOT cache (app.aot)" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Process environment: .* cds=[^ ]*/app/cds/app.aot'"
check "worker uses the AOT cache (worker.aot)" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Query worker .* ready in .* cds [^)]*/app/cds/worker.aot'"
check "app non-dumpable (java execute-only)" non_dumpable "$APP"
check "worker non-dumpable" non_dumpable "$WORKER"
check "key files deleted by the app" test -z "$(as_root sh -c 'ls -d /tmp/cblolz-secrets.* 2>/dev/null' || true)"

echo "Compromised worker (worker credentials, even without the sandbox) trying to reach the key"
refused "find the key in the environment of PID 1 (tini)" worker_sees_key 1
refused "find the key in the app's environment" worker_sees_key "$APP"
refused "read /proc/<app>/environ" as_worker cat "/proc/$APP/environ"
refused "read /proc/<app>/mem" as_worker head -c 1 "/proc/$APP/mem"
refused "read /proc/<app>/maps" as_worker head -c 1 "/proc/$APP/maps"
refused "find the key in any readable file" sh -c \
  "docker exec -u cblolz $NAME grep -rqs --exclude-dir=proc --exclude-dir=sys $CANARY / "
refused "write to the database" as_worker sh -c 'echo x >> /app/data/cblolz.duckdb'
refused "write to the jar" as_worker sh -c 'echo x >> /app/cblolz.jar'
refused "create a file in /app/lib" as_worker touch /app/lib/x.jar
refused "create <database>.tmp (DuckDB spill)" as_worker mkdir /app/data/cblolz.duckdb.tmp
refused "become root (su)" as_worker sh -c 'su -c true root </dev/null'
check "no setuid or setgid program" test -z "$(as_root find / -xdev -type f -perm /6000 2>/dev/null)"
refused "extracted DuckDB library left in /tmp" sh -c \
  "docker exec -u 0 $NAME sh -c 'ls /tmp | grep -q libduckdb'"

# Controls: each program runs under the filter and does something allowed, and the same action
# without the filter works; so a refusal never passes just because the program did not even run.
echo "Compromised worker, under the sandbox"
check "control: bash runs under the filter" in_sandbox /bin/bash -c 'exit 0'
check "control: without the filter, connects to the API on localhost" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" /bin/bash -c "$CONNECT_API"
refused "connect to the API on localhost" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- /bin/bash -c "$CONNECT_API"
refused "connect to the internet" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- /bin/bash -c 'exec 3<>/dev/tcp/1.1.1.1/80'
check "control: sh runs under the filter" in_sandbox /bin/sh -c 'exit 0'
check "control: without the filter, creates a process" as_worker /bin/sh -c '/bin/true & wait'
refused "create a process (fork)" in_sandbox /bin/sh -c '/bin/true & wait'
# A detached process would outlive the dead worker (RT-011): the sandbox is the only defense.
check "control: without the filter, creates a detached process (setsid)" as_worker /usr/bin/setsid -f /bin/true
refused "create a detached process (setsid)" in_sandbox /usr/bin/setsid -f /bin/true
# Switching programs (execve) does not drop the filter: the new program inherits it.
check "the filter survives exec" \
  in_sandbox /bin/sh -c 'exec /bin/grep -q "^Seccomp:[[:space:]]*2" /proc/self/status'
refused "create a process after an exec" in_sandbox /bin/sh -c 'exec /bin/sh -c "/bin/true & wait"'
check "control: signal to itself" in_sandbox /bin/sh -c 'kill -0 $$'
refused "signal to the app" in_sandbox /bin/sh -c "kill -0 $APP"
refused "signal to PID 1 (tini)" in_sandbox /bin/sh -c 'kill -0 1'
refused "signal to everyone (kill -1)" in_sandbox /bin/sh -c 'kill -0 -1'
check "control: unshare runs under the filter" in_sandbox /usr/bin/unshare --version
refused "new namespace (unshare)" in_sandbox /usr/bin/unshare -U /bin/true
check "control: the JVM runs under the filter" in_sandbox /opt/java/openjdk/bin/java -Xmx32m -version
refused "process left behind by the compromised worker" \
  sh -c "docker exec -u 0 $NAME ps -u cblolz -o comm= | grep -vx -e java -e tini"

echo "Worker killed by the app (deadline or memory)"
ready_before=$(docker logs "$NAME" 2>&1 | grep -c 'Query worker .* ready in')
in_app kill -9 "$WORKER"
sleep 2
refused "the old worker dies" as_root test -d "/proc/$WORKER"
check "a new worker starts" wait_ready "$ready_before" 60
check "only one worker alive" test "$(worker_pid | wc -l)" = "1"
check "no zombie processes" test -z "$(as_root ps -eo stat= | grep '^Z' || true)"
check "nothing left in /tmp" test -z "$(as_root sh -c 'ls /tmp | grep -v -e ^tomcat -e ^hsperfdata' || true)"

echo "API (LLM unreachable on purpose)"
api_status=$(http GET /api/status || true)
check "/api/status says ready with the worker up" grep -qx '{"status":"ready"} HTTP200' <<<"$api_status"
ask=$(http POST /api/ask '{"question":"Quantos jogos teve o split 1?"}' || true)
check "question without LLM answers 503 UNAVAILABLE" sh -c "echo '$ask' | grep -q 'UNAVAILABLE.* HTTP503'"
refused "key in the answer" sh -c "echo '$ask' | grep -q $CANARY"
# The key reached the app through the entrypoint's file: without it, the app logs "No API key".
refused "app missing the key ('No API key' in the log)" sh -c "docker logs $NAME 2>&1 | grep -q 'No API key'"
for path in /actuator/env /actuator/heapdump /actuator/configprops; do
  code=$(http GET "$path" | tail -n 1 | sed -E 's/.* HTTP([0-9]+)$/\1/' || true)
  check "$path closed ($code)" test "$code" = 404
done
for path in /actuator /error; do
  page=$(http GET "$path" || true)
  check "$path without a framework page (404 NOT_FOUND)" grep -q 'NOT_FOUND.* HTTP404' <<<"$page"
done
refused "key in the logs" sh -c "docker logs $NAME 2>&1 | grep -q $CANARY"

echo "Memory (limit $MEMORY)"
used=$(docker stats --no-stream --format '{{.MemUsage}}' "$NAME" | cut -d/ -f1)
echo "  container: $used in use"
app_rss=$(status "$APP" VmRSS); worker_rss=$(status "$(worker_pid)" VmRSS)
echo "  app: $app_rss, worker: $worker_rss"
check "container alive (no OOM kill)" test "$(docker inspect -f '{{.State.OOMKilled}} {{.State.Running}}' "$NAME")" = "false true"

if [[ $failures -gt 0 ]]; then
  echo "$failures check(s) failed"
  exit 1
fi
echo "All good"
