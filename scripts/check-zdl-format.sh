#!/usr/bin/env bash
# The Boox writer version is the log contract. Web and the sync server must not parse logs.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

JAVA_WRITER="$(rg -oN 'private static final int VERSION = ([0-9]+)' \
  -r '$1' app/src/main/java/com/zetteldraw/penpoc/data/NotebookPaper.java | head -1)"
test -n "$JAVA_WRITER"
if rg -n 'readSliceIndex|encodeCompact|from ["'\'']@zetteldraw/zdl' web/src server/src shared/sync/src workers/sync/src; then
  echo "web, server, and shared sync must not parse notebook logs" >&2
  exit 1
fi
echo "ZDL contract: Boox writer=$JAVA_WRITER"
