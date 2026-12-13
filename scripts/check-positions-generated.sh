#!/usr/bin/env bash
# Fail when PositionsCore.java or order-vectors.json differ from a fresh emit.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
node scripts/generate-positions.mjs
npm --prefix shared/sync run build >/dev/null
node scripts/write-order-vectors.mjs
git diff --exit-code -- \
  app/src/main/java/com/zetteldraw/penpoc/data/generated/PositionsCore.java \
  shared/zdl/testdata/order-vectors.json
