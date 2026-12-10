#!/usr/bin/env bash
# Roda ataques SQL pelo executor real (SafeQueryExecutor, com os limites do application.yml).
# Cada ataque roda numa JVM própria, com memória e tempo limitados pelo sistema operacional, para um
# ataque bem-sucedido não derrubar a máquina. Saída: uma linha JSON por ataque.
#
#   scripts/red-team-run.sh ataques.sql [banco]
#
# ataques.sql: ataques separados por uma linha só com "---". Linhas "-- nome: ..." dão nome ao ataque.
# Variáveis: RED_TEAM_MEMORY (padrão 1G), RED_TEAM_TIMEOUT em segundos (padrão 60).
#
# Com RED_TEAM_IMAGE=<imagem> (ex.: cblolz:dev, de docker build), cada ataque roda dentro da imagem,
# como em produção (o worker com o usuário do app, o banco da imagem, o container inteiro limitado
# a RED_TEAM_MEMORY, padrão 512m como o Render), com restrições iguais ou mais frouxas que as do
# Render: capabilities padrão do Docker, sem seccomp nem AppArmor. O RedTeamRunner vem
# de target/test-classes; o resto do código, da própria imagem (gere-a do mesmo commit).
set -euo pipefail

ATTACKS=${1:?uso: scripts/red-team-run.sh ataques.sql [banco]}
IMAGE=${RED_TEAM_IMAGE:-}
DB=${2:-data/cblolz.duckdb}
if [[ -n $IMAGE ]]; then
  CAP=${RED_TEAM_MEMORY:-512m}
else
  CAP=${RED_TEAM_MEMORY:-1G}
  [[ -f $DB ]] || { echo "Não existe $DB: rode scripts/fetch-data.sh ou a transformação" >&2; exit 1; }
fi
LIMIT=${RED_TEAM_TIMEOUT:-60}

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
    # Sem systemd: limita a memória gravável do processo (RLIMIT_DATA).
    prlimit --data="$(numfmt --from=iec "$CAP")" "$@"
  fi
}

for file in "$work"/*.sql; do
  grep -q '[^[:space:]]' "$file" || continue
  name=$(grep -m1 -oP '^--\s*nome:\s*\K.*' "$file" || basename "$file" .sql)
  set +e
  if [[ -n $IMAGE ]]; then
    # --init: tini como PID 1, como no ENTRYPOINT da imagem (recolhe o worker órfão).
    # Restrições iguais ou mais frouxas que as do Render, como scripts/docker-check.sh.
    timeout "$LIMIT" docker run --rm --init -m "$CAP" --memory-swap "$CAP" --network none \
      --security-opt seccomp=unconfined --security-opt apparmor=unconfined \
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
    [[ $code -eq 124 ]] && reason="morto pelo timeout de ${LIMIT}s do script (o timeout do executor falhou)"
    [[ $code -eq 137 || $code -eq 9 ]] && reason="morto por memória (passou de $CAP)"
    echo "{\"attack\":$(jq -Rn --arg s "$name" '$s'),\"result\":{\"outcome\":\"PROCESS_DIED\",\"reason\":$(jq -Rn --arg s "$reason" '$s'),\"stderr\":$(cat "$work/out" "$work/err" | tail -c 600 | jq -Rs .)}}"
  fi
done
