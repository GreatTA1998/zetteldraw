#!/usr/bin/env bash
# Fail if ZDL writer/readers drift from shared/zdl/versions.json, or fixtures regress.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

V=shared/zdl/versions.json
test -f "$V"
WRITER="$(node -pe "JSON.parse(require('fs').readFileSync('$V','utf8')).writerVersion")"
MAX="$(node -pe "Math.max(...JSON.parse(require('fs').readFileSync('$V','utf8')).supportedVersions)")"

JAVA_WRITER="$(rg -oN 'private static final int VERSION = ([0-9]+)' \
  -r '$1' app/src/main/java/com/zetteldraw/penpoc/data/NotebookPaper.java | head -1)"
test -n "$JAVA_WRITER"
if [[ "$JAVA_WRITER" != "$WRITER" ]]; then
  echo "NotebookPaper VERSION=$JAVA_WRITER != versions.json writerVersion=$WRITER" >&2
  exit 1
fi
if (( WRITER > MAX )); then
  echo "writerVersion $WRITER > max supportedVersions $MAX" >&2
  exit 1
fi
if rg -n 'const VERSION(_LEGACY)?\s*=' web/src/lib/zdl-paper.ts server/src/zdl.ts 2>/dev/null; then
  echo "web/server must not redefine VERSION — import @zetteldraw/zdl" >&2
  exit 1
fi
if ! rg -q '@zetteldraw/zdl' web/src/lib/zdl-paper.ts server/src/zdl.ts; then
  echo "web/server must import @zetteldraw/zdl" >&2
  exit 1
fi

echo "ZDL contract: writer=$WRITER maxSupported=$MAX"
(cd shared/zdl && npm ci && npm test)
