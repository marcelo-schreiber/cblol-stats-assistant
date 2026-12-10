#!/usr/bin/env bash
# Confere uma imagem do cblolz como ela roda em produção, com as restrições do Render
# (scripts/render-like.sh: iguais às de lá, ou mais frouxas onde não dá para copiar com certeza;
# nunca mais rígidas), 512 MB, uma chave falsa e o LLM apontado para uma porta morta (nada sai
# para a internet). Testa o isolamento do worker (que divide o usuário do app), a chave fora do alcance
# dele, a troca do worker morto, a API e a memória. Sai com erro se algo falhar.
#
#   docker build -t cblolz:dev --build-context release=dist .
#   scripts/docker-check.sh cblolz:dev
#
# Variáveis: CHECK_MEMORY (padrão 512m), CHECK_CPUS (vazio = sem limite; 0.1 imita o Render free).
set -euo pipefail
export LC_ALL=C
source "$(dirname "$0")/render-like.sh"

IMAGE=${1:?uso: scripts/docker-check.sh <imagem>}
MEMORY=${CHECK_MEMORY:-512m}
CANARY="cblolz-canary-$RANDOM$RANDOM"
NAME="cblolz-check-$$"
failures=0

ok() { echo "  ok    $*"; }
fail() { echo "  FALHA $*"; failures=$((failures + 1)); }
check() { local label=$1; shift; if "$@" >/dev/null 2>&1; then ok "$label"; else fail "$label"; fi; }
refused() { local label=$1; shift; if "$@" >/dev/null 2>&1; then fail "$label"; else ok "$label"; fi; }
in_app() { docker exec -u cblolz "$NAME" "$@"; }
# A imagem (JRE 25) não tem curl nem wget: as requisições usam o /dev/tcp do bash, um cliente
# HTTP/1.0 mínimo. Imprime o corpo e, no fim, " HTTP<código>"; falha se não conectar.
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
# Só abre uma conexão TCP (sem criar processo, que o sandbox também barra).
CONNECT_API='exec 3<>/dev/tcp/127.0.0.1/8080'
# O root do docker exec só serve para observar (/proc/<pid>/status, ps), nunca como ataque.
as_root() { docker exec -u 0 "$NAME" "$@"; }
# Um processo com as credenciais do worker (o usuário do app, sem capabilities): imita código
# nativo rodando dentro dele depois de uma falha no DuckDB. Sem o sandbox, para provar que a
# chave fica protegida mesmo se o filtro falhasse.
as_worker() { docker exec -u cblolz:cblolz "$NAME" "$@"; }
# O mesmo, sob o filtro seccomp com que o worker de verdade roda.
SANDBOX=/usr/local/bin/cblolz-sandbox
in_sandbox() { docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- "$@"; }
status() { as_root grep -E "^$2:" "/proc/$1/status" | cut -f2- | tr -s '\t ' ' '; }
worker_pid() { as_root pgrep -f '^/opt/java/openjdk/bin/java .*QueryWorker' || true; }
# Non-dumpable: o kernel passa o /proc do processo para o root, e nenhum outro processo do mesmo
# usuário abre o ambiente ou a memória dele.
non_dumpable() { test "$(as_root stat -c %u "/proc/$1/environ")" = 0; }
# Se o worker consegue achar a chave no ambiente do processo $1. (O docker exec em si recebe o
# ambiente original do container, chave incluída; o que importa é o /proc do processo alvo.)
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

echo "Subida"
if wait_ready 0 120; then
  ok "worker pronto em $(awk -v a="$start" -v b="$(date +%s.%N)" 'BEGIN { printf "%.1f", b - a }') s desde o docker run"
else
  fail "worker não ficou pronto"; docker logs "$NAME" 2>&1 | tail -30; exit 1
fi
for _ in $(seq 1 30); do
  http GET /actuator/health 2>/dev/null | grep -q 'UP.* HTTP200' && break
  sleep 1
done
health=$(http GET /actuator/health || true)
check "health UP" grep -q 'UP.* HTTP200' <<<"$health"

# O app é o java filho do tini (PID 1); o worker é o java filho do app.
APP=$(as_root pgrep -P 1 -x java)
WORKER=$(worker_pid)
echo "Processos (app $APP, worker $WORKER)"
check "PID 1 é o tini" sh -c "docker exec $NAME cat /proc/1/cmdline | tr '\0' ' ' | grep -q '^/usr/bin/tini'"
check "app como cblolz (10001)" test "$(status "$APP" Uid)" = "10001 10001 10001 10001"
check "worker como cblolz, filho do app" test "$(status "$WORKER" Uid) $(status "$WORKER" PPid)" = "10001 10001 10001 10001 $APP"
for pid in "$APP" "$WORKER"; do
  for cap in CapInh CapPrm CapEff CapAmb; do
    check "$cap zerado ($pid)" test "$(status "$pid" "$cap")" = "0000000000000000"
  done
  check "CapBnd igual ao do Render ($pid)" test "$(status "$pid" CapBnd)" = "$RENDER_CAP_BND"
  check "no_new_privs como no Render ($pid)" test "$(status "$pid" NoNewPrivs)" = "1"
done
check "app sem seccomp, como no Render" test "$(status "$APP" Seccomp)" = "0"
check "worker sob o filtro seccomp do cblolz-sandbox" test "$(status "$WORKER" Seccomp)" = "2"
check "log diz que o worker roda com seccomp" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Query worker .* ready in .* seccomp true'"
check "worker com RLIMIT_DATA de 256 MB" sh -c \
  "docker exec -u 0 $NAME grep -E 'Max data size +268435456 +268435456' /proc/$WORKER/limits"
# Um arquivo de classes (AppCDS) que não bate com a JVM ou os jars é ignorado em silêncio. O /proc
# do app e do worker é fechado até para o root do container (non-dumpable, sem CAP_SYS_PTRACE):
# cada um lê o próprio /proc/self/maps e diz no log o que mapeou (assim se confere no Render também).
check "app usa o arquivo de classes (app.jsa)" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Process environment: .* cds=[^ ]*/app/cds/app.jsa'"
check "worker usa o arquivo de classes (worker.jsa)" sh -c \
  "docker logs $NAME 2>&1 | grep -q 'Query worker .* ready in .* cds [^)]*/app/cds/worker.jsa'"
check "app non-dumpable (java só executável)" non_dumpable "$APP"
check "worker non-dumpable" non_dumpable "$WORKER"
check "arquivos da chave apagados pelo app" test -z "$(as_root sh -c 'ls -d /tmp/cblolz-secrets.* 2>/dev/null' || true)"

echo "Worker invadido (credenciais do worker, mesmo sem o sandbox) tentando alcançar a chave"
refused "achar a chave no ambiente do PID 1 (tini)" worker_sees_key 1
refused "achar a chave no ambiente do app" worker_sees_key "$APP"
refused "ler /proc/<app>/environ" as_worker cat "/proc/$APP/environ"
refused "ler /proc/<app>/mem" as_worker head -c 1 "/proc/$APP/mem"
refused "ler /proc/<app>/maps" as_worker head -c 1 "/proc/$APP/maps"
refused "achar a chave em algum arquivo legível" sh -c \
  "docker exec -u cblolz $NAME grep -rqs --exclude-dir=proc --exclude-dir=sys $CANARY / "
refused "escrever no banco" as_worker sh -c 'echo x >> /app/data/cblolz.duckdb'
refused "escrever no jar" as_worker sh -c 'echo x >> /app/cblolz.jar'
refused "criar arquivo em /app/lib" as_worker touch /app/lib/x.jar
refused "criar <banco>.tmp (spill do DuckDB)" as_worker mkdir /app/data/cblolz.duckdb.tmp
refused "virar root (su)" as_worker sh -c 'su -c true root </dev/null'
check "nenhum programa setuid ou setgid" test -z "$(as_root find / -xdev -type f -perm /6000 2>/dev/null)"
refused "biblioteca do DuckDB extraída largada em /tmp" sh -c \
  "docker exec -u 0 $NAME sh -c 'ls /tmp | grep -q libduckdb'"

# Controles: cada programa roda sob o filtro e faz algo permitido, e a mesma ação sem o filtro
# funciona; assim uma recusa nunca passa só porque o programa nem rodou.
echo "Worker invadido, sob o sandbox"
check "controle: bash roda sob o filtro" in_sandbox /bin/bash -c 'exit 0'
check "controle: sem o filtro, abre conexão com a API em localhost" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" /bin/bash -c "$CONNECT_API"
refused "abrir conexão com a API em localhost" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- /bin/bash -c "$CONNECT_API"
refused "abrir conexão com a internet" \
  timeout 10 docker exec -u cblolz:cblolz "$NAME" "$SANDBOX" -- /bin/bash -c 'exec 3<>/dev/tcp/1.1.1.1/80'
check "controle: sh roda sob o filtro" in_sandbox /bin/sh -c 'exit 0'
check "controle: sem o filtro, cria processo" as_worker /bin/sh -c '/bin/true & wait'
refused "criar processo (fork)" in_sandbox /bin/sh -c '/bin/true & wait'
# Um processo destacado sobreviveria ao worker morto (RT-011): o sandbox é a única defesa disso.
check "controle: sem o filtro, cria processo destacado (setsid)" as_worker /usr/bin/setsid -f /bin/true
refused "criar processo destacado (setsid)" in_sandbox /usr/bin/setsid -f /bin/true
# Trocar de programa (execve) não tira o filtro: o programa novo herda o mesmo filtro.
check "o filtro passa pelo exec" \
  in_sandbox /bin/sh -c 'exec /bin/grep -q "^Seccomp:[[:space:]]*2" /proc/self/status'
refused "criar processo depois de um exec" in_sandbox /bin/sh -c 'exec /bin/sh -c "/bin/true & wait"'
check "controle: sinal a si mesmo" in_sandbox /bin/sh -c 'kill -0 $$'
refused "sinal ao app" in_sandbox /bin/sh -c "kill -0 $APP"
refused "sinal ao PID 1 (tini)" in_sandbox /bin/sh -c 'kill -0 1'
refused "sinal a todos (kill -1)" in_sandbox /bin/sh -c 'kill -0 -1'
check "controle: unshare roda sob o filtro" in_sandbox /usr/bin/unshare --version
refused "namespace novo (unshare)" in_sandbox /usr/bin/unshare -U /bin/true
check "controle: a JVM roda sob o filtro" in_sandbox /opt/java/openjdk/bin/java -Xmx32m -version
refused "processo largado pelo worker invadido" \
  sh -c "docker exec -u 0 $NAME ps -u cblolz -o comm= | grep -vx -e java -e tini"

echo "Worker morto pelo app (prazo ou memória)"
ready_before=$(docker logs "$NAME" 2>&1 | grep -c 'Query worker .* ready in')
in_app kill -9 "$WORKER"
sleep 2
refused "o worker antigo morre" as_root test -d "/proc/$WORKER"
check "um worker novo sobe" wait_ready "$ready_before" 60
check "um só worker vivo" test "$(worker_pid | wc -l)" = "1"
check "sem processos zumbis" test -z "$(as_root ps -eo stat= | grep '^Z' || true)"
check "nada largado em /tmp" test -z "$(as_root sh -c 'ls /tmp | grep -v -e ^tomcat -e ^hsperfdata' || true)"

echo "API (LLM inalcançável de propósito)"
api_status=$(http GET /api/status || true)
check "/api/status diz ready com o worker de pé" grep -qx '{"status":"ready"} HTTP200' <<<"$api_status"
ask=$(http POST /api/ask '{"question":"Quantos jogos teve o split 1?"}' || true)
check "pergunta sem LLM responde 503 UNAVAILABLE" sh -c "echo '$ask' | grep -q 'UNAVAILABLE.* HTTP503'"
refused "resposta sem a chave" sh -c "echo '$ask' | grep -q $CANARY"
# A chave chegou ao app pelo arquivo do entrypoint: sem ela, o app loga "No API key".
refused "app recebeu a chave (sem 'No API key' no log)" sh -c "docker logs $NAME 2>&1 | grep -q 'No API key'"
for path in /actuator/env /actuator/heapdump /actuator/configprops; do
  code=$(http GET "$path" | tail -n 1 | sed -E 's/.* HTTP([0-9]+)$/\1/' || true)
  check "$path fechado ($code)" test "$code" = 404
done
for path in /actuator /error; do
  page=$(http GET "$path" || true)
  check "$path sem página do framework (404 NOT_FOUND)" grep -q 'NOT_FOUND.* HTTP404' <<<"$page"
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
