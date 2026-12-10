#!/usr/bin/env bash
# Fail if ZDL readers/writers drift from shared/zdl/versions.json, or if any
# reader rejects a supported golden fixture / accepts an unsupported version.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

VERSIONS="$ROOT/shared/zdl/versions.json"
test -f "$VERSIONS"

WRITER="$(node -e "console.log(JSON.parse(require('fs').readFileSync('shared/zdl/versions.json','utf8')).writerVersion)")"
SUPPORTED="$(node -e "console.log(JSON.parse(require('fs').readFileSync('shared/zdl/versions.json','utf8')).supportedVersions.join(','))")"

# Device writer version byte must match the contract.
JAVA_WRITER="$(rg -oN 'public static final int WRITER_VERSION = ([0-9]+)' \
  -r '$1' app/src/main/java/com/zetteldraw/penpoc/data/NotebookPaper.java | head -1)"
test -n "$JAVA_WRITER"
if [[ "$JAVA_WRITER" != "$WRITER" ]]; then
  echo "NotebookPaper.WRITER_VERSION=$JAVA_WRITER != versions.json writerVersion=$WRITER" >&2
  exit 1
fi

# No second copy of MAGIC/VERSION constants in web or server adapters.
if rg -n 'const VERSION(_LEGACY)?\s*=' web/src/lib/zdl-paper.ts server/src/zdl.ts 2>/dev/null; then
  echo "web/server must re-export @zetteldraw/zdl — no local VERSION constants" >&2
  exit 1
fi
if ! rg -q '@zetteldraw/zdl' web/src/lib/zdl-paper.ts server/src/zdl.ts; then
  echo "web/server zdl modules must import @zetteldraw/zdl" >&2
  exit 1
fi

# Writer must not be ahead of any reader support list.
MAX_SUPPORTED="$(node -e "console.log(Math.max(...JSON.parse(require('fs').readFileSync('shared/zdl/versions.json','utf8')).supportedVersions))")"
if (( WRITER > MAX_SUPPORTED )); then
  echo "writerVersion $WRITER > max supportedVersions $MAX_SUPPORTED" >&2
  exit 1
fi

echo "ZDL contract: writer=$WRITER supported=[$SUPPORTED]"

(cd shared/zdl && npm ci && npm test)
(cd server && npm ci && npm run pretest && npx vitest run test/unit/zdl.test.ts)
(cd web && npm ci && npm test -- src/lib/zdl-paper.test.ts)
