#!/usr/bin/env bash
# Packages the data for a GitHub Release: the raw data (raw/) and the database (data/), compressed
# with zstd, plus a SHA256SUMS. The output is reproducible: the same files give the same bytes (tar
# with fixed order, dates and owner).
#
#   scripts/package-data.sh            # raw/lta-south-2025 + data/cblolz.duckdb -> dist/
#
# Optional variables: RAW_DIR, DB, OUT.
set -euo pipefail

RAW_DIR=${RAW_DIR:-raw/lta-south-2025}
DB=${DB:-data/cblolz.duckdb}
OUT=${OUT:-dist}

for tool in tar zstd sha256sum; do
  command -v "$tool" >/dev/null || { echo "Missing program: $tool" >&2; exit 1; }
done
[[ -d $RAW_DIR ]] || { echo "$RAW_DIR does not exist: run the ingestion (ingest profile) or fetch-data.sh" >&2; exit 1; }
[[ -f $DB ]] || { echo "$DB does not exist: run the transformation (transform profile)" >&2; exit 1; }

mkdir -p "$OUT"
raw_name=$(basename "$RAW_DIR")
raw_archive="raw-$raw_name.tar.zst"
db_archive="$(basename "$DB").zst"

tar --sort=name --mtime='2025-01-01 00:00:00Z' --owner=0 --group=0 --numeric-owner \
  --format=gnu -C "$(dirname "$RAW_DIR")" -cf - "$raw_name" \
  | zstd -q -19 -T0 -f -o "$OUT/$raw_archive"
zstd -q -19 -T0 -f "$DB" -o "$OUT/$db_archive"

(cd "$OUT" && sha256sum "$raw_archive" "$db_archive" > SHA256SUMS)
echo "Files in $OUT/:"
(cd "$OUT" && ls -l "$raw_archive" "$db_archive" SHA256SUMS && cat SHA256SUMS)
