#!/usr/bin/env bash
# Baixa os dados de um GitHub Release, confere o SHA-256 e extrai em raw/ e data/. Com isso dá para
# rodar a transformação (ou usar o banco direto) sem credenciais do Leaguepedia.
#
#   scripts/fetch-data.sh data-lta-south-2025-v1
#
# Variáveis opcionais: REPO (dono/nome no GitHub; padrão: o remote origin), BASE_URL (padrão:
# https://github.com/$REPO/releases/download), DEST (padrão: diretório atual). Com GH_TOKEN (e sem
# BASE_URL), baixa pelo gh, que também lê Releases de repositório privado (é o caso do CI).
set -euo pipefail

TAG=${1:?uso: scripts/fetch-data.sh <tag do release>}
DEST=${DEST:-.}
USE_GH=false
if [[ -z ${BASE_URL:-} ]]; then
  if [[ -z ${REPO:-} ]]; then
    origin=$(git remote get-url origin)
    REPO=$(sed -E 's#^(https://github\.com/|git@github\.com:)##; s#\.git$##' <<<"$origin")
  fi
  BASE_URL="https://github.com/$REPO/releases/download"
  [[ -n ${GH_TOKEN:-} ]] && USE_GH=true
fi

for tool in curl tar zstd sha256sum; do
  command -v "$tool" >/dev/null || { echo "Falta o programa: $tool" >&2; exit 1; }
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

if $USE_GH; then
  command -v gh >/dev/null || { echo "Falta o programa: gh (ou tire o GH_TOKEN)" >&2; exit 1; }
  gh release download "$TAG" --repo "$REPO" --dir "$work"
else
  curl -fsSL "$BASE_URL/$TAG/SHA256SUMS" -o "$work/SHA256SUMS"
  while read -r _ name; do
    echo "Baixando $name"
    curl -fsSL "$BASE_URL/$TAG/$name" -o "$work/$name"
  done < "$work/SHA256SUMS"
fi
(cd "$work" && sha256sum --quiet -c SHA256SUMS)

mkdir -p "$DEST/raw" "$DEST/data"
while read -r _ name; do
  case $name in
    raw-*.tar.zst) zstd -q -d -c "$work/$name" | tar -C "$DEST/raw" -xf - ;;
    *.duckdb.zst) zstd -q -d -f "$work/$name" -o "$DEST/data/${name%.zst}" ;;
    *) echo "Arquivo inesperado no release: $name" >&2; exit 1 ;;
  esac
  echo "Extraído $name"
done < "$work/SHA256SUMS"
