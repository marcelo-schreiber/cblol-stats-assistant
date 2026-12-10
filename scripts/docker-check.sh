#!/usr/bin/env bash
# Confere uma imagem do cblolz como ela roda em produção: sobe o container com 512 MB, uma chave
# falsa e o LLM apontado para uma porta morta (nada sai para a internet), e testa o isolamento do
# worker, a troca do worker depois de morto, a API e a memória. Sai com erro se algo falhar.
#
#   docker build -t cblolz:dev --build-context release=dist .
#   scripts/docker-check.sh cblolz:dev
#
# Variáveis: CHECK_MEMORY (padrão 512m), CHECK_CPUS (vazio = sem limite; 0.1 imita o Render free),
# CHECK_MODE: user (padrão: o worker com usuário próprio) ou render (como no Render: container sem
# capabilities, --cap-drop ALL, e QUERY_WORKER_RUN_AS_USER=none; o worker divide o usuário do app,
# e quem protege a chave é o app ser non-dumpable).
set -euo pipefail
export LC_ALL=C

IMAGE=${1:?uso: scripts/docker-check.sh <imagem>}
MEMORY=${CHECK_MEMORY:-512m}
MODE=${CHECK_MODE:-user}
case $MODE in
  user) WORKER_USER=cblolz-worker; WORKER_UID=10002; mode_args=() ;;
  render) WORKER_USER=cblolz; WORKER_UID=10001
    mode_args=(--cap-drop ALL -e QUERY_WORKER_RUN_AS_USER=none) ;;
  *) echo "CHECK_MODE deve ser user ou render" >&2; exit 2 ;;
esac
user_mode() { [[ $MODE == user ]]; }
CANARY="cblolz-canary-$RANDOM$RANDOM"
NAME="cblolz-check-$$"
failures=0

ok() { echo "  ok    $*"; }
fail() { echo "  FALHA $*"; failures=$((failures + 1)); }
check() { local label=$1; shift; if "$@" >/dev/null 2>&1; then ok "$label"; else fail "$label"; fi; }
refused() { local label=$1; shift; if "$@" >/dev/null 2>&1; then fail "$label"; else ok "$label"; fi; }
in_app() { docker exec -u cblolz "$NAME" "$@"; }
as_root() { docker exec -u 0 "$NAME" "$@"; }
# Um processo com as credenciais do worker (usuário próprio, no_new_privs): imita código nativo
# rodando dentro dele depois de uma falha no DuckDB.
as_worker() { docker exec -u "$WORKER_USER:$WORKER_USER" "$NAME" setpriv --no-new-privs -- "$@"; }
status() { as_root grep -E "^$2:" "/proc/$1/status" | cut -f2- | tr -s '\t ' ' '; }
keeper_pid() { as_root pgrep -f '^/bin/sh -c exec 3<&0' || true; }
worker_pid() { as_root pgrep -u "$WORKER_USER" -f '^/opt/java/openjdk/bin/java .*QueryWorker' || true; }
# Non-dumpable: o kernel passa o /proc do processo para o root, e nenhum outro processo do mesmo
# usuário abre o ambiente ou a memória dele.
non_dumpable() { test "$(as_root stat -c %u "/proc/$1/environ")" = 0; }
# Se o usuário $1 consegue ler a chave no ambiente do processo $2. (O docker exec em si recebe o
# ambiente original do container, chave incluída; o que importa é o /proc do processo alvo.)
environ_has_canary() {
  docker exec -u "$1" "$NAME" cat "/proc/$2/environ" 2>/dev/null | tr '\0' '\n' | grep -q "$CANARY"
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
echo "Modo $MODE"
docker run -d --name "$NAME" -m "$MEMORY" --memory-swap "$MEMORY" "${cpus[@]}" "${mode_args[@]}" \
  -e EMPIRIOLABS_API_KEY="$CANARY" -e LLM_BASE_URL=http://127.0.0.1:9 "$IMAGE" >/dev/null

echo "Subida"
if wait_ready 0 120; then
  ok "worker pronto em $(awk -v a="$start" -v b="$(date +%s.%N)" 'BEGIN { printf "%.1f", b - a }') s desde o docker run"
else
  fail "worker não ficou pronto"; docker logs "$NAME" 2>&1 | tail -30; exit 1
fi
for _ in $(seq 1 30); do
  in_app curl -fs localhost:8080/actuator/health 2>/dev/null | grep -q UP && break
  sleep 1
done
check "health UP" sh -c "docker exec $NAME curl -fs localhost:8080/actuator/health | grep -q UP"

# O app é o java filho do tini (PID 1); no modo render o worker também é um java do usuário cblolz.
APP=$(as_root pgrep -P 1 -x java)
KEEPER=$(keeper_pid)
WORKER=$(worker_pid)
echo "Processos (app $APP, keeper $KEEPER, worker $WORKER)"
check "PID 1 é o tini" sh -c "docker exec $NAME cat /proc/1/cmdline | tr '\0' ' ' | grep -q '^/usr/bin/tini'"
check "app como cblolz (10001)" test "$(status "$APP" Uid)" = "10001 10001 10001 10001"
check "app sem capabilities" test "$(status "$APP" CapEff)" = "0000000000000000"
check "worker como $WORKER_USER ($WORKER_UID)" test "$(status "$WORKER" Uid)" = "$WORKER_UID $WORKER_UID $WORKER_UID $WORKER_UID"
user_mode && check "worker sem grupos extras" test -z "$(status "$WORKER" Groups | tr -d ' ')"
for cap in CapInh CapPrm CapEff CapAmb; do
  check "worker com $cap zerado" test "$(status "$WORKER" "$cap")" = "0000000000000000"
done
user_mode && check "worker com no_new_privs" test "$(status "$WORKER" NoNewPrivs)" = "1"
check "worker com RLIMIT_DATA de 256 MB" sh -c \
  "docker exec -u 0 $NAME grep -E 'Max data size +268435456 +268435456' /proc/$WORKER/limits"
check "app non-dumpable (java só executável)" non_dumpable "$APP"
# O runtime pode subir o PID 1 ainda com capabilities, e aí o tini fica dumpable: por isso a chave
# nem chega ao ambiente dele (o entrypoint a passa ao app por um arquivo, que o app apaga).
refused "chave fora do ambiente do PID 1 (tini)" environ_has_canary cblolz 1
refused "chave fora do ambiente do app (lido como root)" environ_has_canary 0 "$APP"
check "arquivos da chave apagados pelo app" test -z "$(as_root sh -c 'ls -d /tmp/cblolz-secrets.* 2>/dev/null' || true)"
check "worker non-dumpable" non_dumpable "$WORKER"
if user_mode; then
  refused "chave fora do ambiente do keeper" sh -c \
    "docker exec -u 0 $NAME cat /proc/$KEEPER/environ | grep -q $CANARY"
else
  check "sem keeper (worker filho direto do app)" test -z "$KEEPER"
  check "worker filho do app" test "$(status "$WORKER" PPid)" = "$APP"
fi

echo "Worker invadido (credenciais do worker) tentando alcançar o app"
refused "achar a chave em /proc/1/environ (tini)" environ_has_canary "$WORKER_USER" 1
refused "ler /proc/<app>/environ" as_worker cat "/proc/$APP/environ"
refused "ler /proc/<app>/mem" as_worker head -c 1 "/proc/$APP/mem"
refused "ler /proc/<app>/maps" as_worker head -c 1 "/proc/$APP/maps"
if user_mode; then
  refused "ler /proc/<keeper>/environ" as_worker cat "/proc/$KEEPER/environ"
  refused "sinal ao app" as_worker kill -0 "$APP"
  refused "sinal ao keeper" as_worker kill -0 "$KEEPER"
  refused "listar /usr/local/lib/cblolz" as_worker ls /usr/local/lib/cblolz
  refused "ler os temporários do app em /tmp" as_worker sh -c 'ls -A /tmp/tomcat.*/'
fi
refused "rodar o setpriv privilegiado" as_worker /usr/local/lib/cblolz/setpriv --reuid=0 true
refused "escrever no banco" as_worker sh -c 'echo x >> /app/data/cblolz.duckdb'
refused "escrever no jar" as_worker sh -c 'echo x >> /app/cblolz.jar'
refused "criar arquivo em /app/lib" as_worker touch /app/lib/x.jar
refused "criar <banco>.tmp (spill do DuckDB)" as_worker mkdir /app/data/cblolz.duckdb.tmp
refused "su para root" as_worker sh -c 'su -c true root </dev/null'
check "nenhum programa setuid ou setgid" test -z "$(as_root find / -xdev -type f -perm /6000 2>/dev/null)"
refused "biblioteca do DuckDB extraída largada em /tmp" sh -c \
  "docker exec -u 0 $NAME sh -c 'ls /tmp | grep -q libduckdb'"

echo "Worker morto pelo app (prazo ou memória)"
ready_before=$(docker logs "$NAME" 2>&1 | grep -c 'Query worker .* ready in')
if user_mode; then
  in_app kill -9 "$KEEPER"
  sleep 2
  refused "o worker antigo morre com o keeper" as_root test -d "/proc/$WORKER"
else
  in_app kill -9 "$WORKER"
  sleep 2
  refused "o worker antigo morre" as_root test -d "/proc/$WORKER"
fi
check "um worker novo sobe" wait_ready "$ready_before" 60
check "um só worker vivo" test "$(worker_pid | wc -l)" = "1"
check "sem processos zumbis" test -z "$(as_root ps -eo stat= | grep '^Z' || true)"
check "nada largado em /tmp" test -z "$(as_root sh -c 'ls /tmp | grep -v -e ^tomcat -e ^hsperfdata' || true)"

echo "API (LLM inalcançável de propósito)"
ask=$(in_app curl -s -m 30 -w ' HTTP%{http_code}' -H 'Content-Type: application/json' \
  -d '{"question":"Quantos jogos teve o split 1?"}' localhost:8080/api/ask || true)
check "pergunta sem LLM responde 503 UNAVAILABLE" sh -c "echo '$ask' | grep -q 'UNAVAILABLE.* HTTP503'"
refused "resposta sem a chave" sh -c "echo '$ask' | grep -q $CANARY"
# A chave chegou ao app pelo arquivo do entrypoint: sem ela, o app loga "No API key".
refused "app recebeu a chave (sem 'No API key' no log)" sh -c "docker logs $NAME 2>&1 | grep -q 'No API key'"
for path in /actuator/env /actuator/heapdump /actuator/configprops /actuator; do
  code=$(in_app curl -s -o /dev/null -w '%{http_code}' "localhost:8080$path" || true)
  # /actuator lists only health.
  if [[ $path == /actuator ]]; then
    check "/actuator lista só o health" sh -c \
      "docker exec $NAME curl -s localhost:8080/actuator | grep -qv -e env -e heapdump"
  else
    check "$path fechado ($code)" test "$code" = 404
  fi
done
refused "logs sem a chave" sh -c "docker logs $NAME 2>&1 | grep -q $CANARY"

echo "Memória (limite $MEMORY)"
used=$(docker stats --no-stream --format '{{.MemUsage}}' "$NAME" | cut -d/ -f1)
echo "  container: $used em uso"
app_rss=$(status "$APP" VmRSS); worker_rss=$(status "$(worker_pid)" VmRSS)
echo "  app: $app_rss, worker: $worker_rss"
check "container vivo (sem OOM kill)" test "$(docker inspect -f '{{.State.OOMKilled}} {{.State.Running}}' "$NAME")" = "false true"

if [[ $failures -gt 0 ]]; then
  echo "$failures verificação(ões) falharam"
  exit 1
fi
echo "Tudo certo"
