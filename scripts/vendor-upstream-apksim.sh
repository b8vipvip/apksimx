#!/usr/bin/env bash
set -euo pipefail

SOURCE_DIR="${1:?usage: vendor-upstream-apksim.sh <upstream-checkout> [destination]}"
DEST_DIR="${2:-vendor/upstream-apksim}"

if [[ ! -f "$SOURCE_DIR/LICENSE" || ! -f "$SOURCE_DIR/NOTICE" ]]; then
  echo "Upstream checkout is missing LICENSE or NOTICE" >&2
  exit 1
fi

mkdir -p "$DEST_DIR"
rsync -a --delete \
  --exclude='.git/' \
  --exclude='testapks/' \
  --exclude='*.apk' --exclude='*.apks' --exclude='*.xapk' --exclude='*.apkm' \
  --exclude='*.class' --exclude='*.jar' --exclude='*.so' --exclude='*.dylib' \
  --exclude='.gradle/' --exclude='build/' --exclude='node_modules/' \
  "$SOURCE_DIR/" "$DEST_DIR/"

git -C "$SOURCE_DIR" rev-parse HEAD > "$DEST_DIR/UPSTREAM_COMMIT"
echo "Vendored APKSIM source at $(cat "$DEST_DIR/UPSTREAM_COMMIT")"
