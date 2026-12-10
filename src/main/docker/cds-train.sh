#!/bin/sh
# Runs once while the image is built (Dockerfile, last stage): starts the app and the SQL worker the
# way the container does and saves the classes each one loaded into a class data archive (AppCDS).
# The JVM maps it at start instead of reading and checking those classes again: at Render's
# 0.1 CPU, the app starts in ~20 s instead of ~29 s and a worker (also every one that replaces a
# killed worker, RT-010) in ~5 s instead of ~13 s, with the native library already extracted.
#
# An archive only serves the same JVM and the same jars (path, size and date), hence here, in the
# image itself. One that does not match is ignored with a warning; scripts/docker-check.sh checks
# that both are really mapped.
#
#   cds-train.sh <app JVM options...>
# The app's options are the ENTRYPOINT's. The worker's come from WorkerProcess.command (those that
# matter to an archive: heap, GC) and from QUERY_WORKER_JVM_OPTIONS.
set -eu
out=/app/cds
mkdir -p "$out"
cd "$(mktemp -d)"

# The app: up to a refreshed context (beans, web server), then out. No worker here.
java "$@" -XX:ArchiveClassesAtExit="$out/app.jsa" -Dspring.context.exit=onRefresh \
  -jar /app/cblolz.jar --query.worker.eager-start=false --logging.level.root=warn

# The worker: its config, one query with a join, an aggregate and an ORDER BY, then end of input.
# Its parent must not be PID 1 (it would stop at once): run this script under tini -s. The protocol
# goes to descriptor 3, as WorkerProcess starts it; its stdout goes to stderr.
printf '%s\n' \
  '{"database":"/app/data/cblolz.duckdb","maxRows":200,"maxCellChars":2000,"maxListElements":100,"maxResponseBytes":262144,"timeoutMillis":5000,"memoryLimit":"128MB","threads":1,"maxSqlLength":10000,"maxDepth":64,"maxConcurrent":2}' \
  '{"id":1,"sql":"SELECT t.organization, count(*) AS games, sum(s.kills) AS kills FROM team_game_stats s JOIN teams t ON t.id = s.team_id GROUP BY t.organization ORDER BY kills DESC"}' \
  | java -Xmx64m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:-UsePerfData \
      -Dlogback.configurationFile=logback-worker.xml --enable-native-access=ALL-UNNAMED \
      -Djava.library.path=/app/native -Xlog:disable -Xlog:all=warning:stderr \
      -XX:ArchiveClassesAtExit="$out/worker.jsa" \
      -cp /app/cblolz.jar com.cblolz.query.QueryWorker 3>worker.out 1>&2

# Both ran for real: the worker opened the database and answered the query with rows.
grep -q '^{"ready":true' worker.out
grep -q '"id":1,"result":{.*"organization".*"error":null' worker.out
test -s "$out/app.jsa"
test -s "$out/worker.jsa"
chmod 0444 "$out"/*.jsa
