#!/usr/bin/env bash
# Empacota os dados para um GitHub Release: o cru (raw/) e o banco (data/), comprimidos com zstd,
# mais um SHA256SUMS. A saída é reprodutível: os mesmos arquivos dão os mesmos bytes (tar com ordem,
# datas e dono fixos).
#
#   scripts/package-data.sh            # raw/lta-south-2025 + data/cblolz.duckdb -> dist/
#
# Variáveis opcionais: RAW_DIR, DB, OUT.
set -euo pipefail

RAW_DIR=${RAW_DIR:-raw/lta-south-2025}
DB=${DB:-data/cblolz.duckdb}
OUT=${OUT:-dist}

for tool in tar zstd sha256sum; do
  command -v "$tool" >/dev/null || { echo "Falta o programa: $tool" >&2; exit 1; }
done
[[ -d $RAW_DIR ]] || { echo "Não existe $RAW_DIR: rode a ingestão (perfil ingest) ou o fetch-data.sh" >&2; exit 1; }
[[ -f $DB ]] || { echo "Não existe $DB: rode a transformação (perfil transform)" >&2; exit 1; }

mkdir -p "$OUT"
raw_name=$(basename "$RAW_DIR")
raw_archive="raw-$raw_name.tar.zst"
db_archive="$(basename "$DB").zst"

tar --sort=name --mtime='2025-01-01 00:00:00Z' --owner=0 --group=0 --numeric-owner \
  --format=gnu -C "$(dirname "$RAW_DIR")" -cf - "$raw_name" \
  | zstd -q -19 -T0 -f -o "$OUT/$raw_archive"
zstd -q -19 -T0 -f "$DB" -o "$OUT/$db_archive"

(cd "$OUT" && sha256sum "$raw_archive" "$db_archive" > SHA256SUMS)
echo "Arquivos em $OUT/:"
(cd "$OUT" && ls -l "$raw_archive" "$db_archive" SHA256SUMS && cat SHA256SUMS)
