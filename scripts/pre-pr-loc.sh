#!/bin/sh
# Print the net LOC report and fail when production net is above +5
# without a commit trailer "LOC-OK: reason".
# Usage: scripts/pre-pr-loc.sh [pr-base]
set -eu
cd "$(dirname "$0")/.."
base=${1:-${PR_LOC_BASE:-}}
if [ -z "$base" ]; then
  up=$(git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' 2>/dev/null || true)
  cur=$(git rev-parse --abbrev-ref HEAD)
  if [ -n "$up" ] && [ "${up#origin/}" != "$cur" ]; then
    base=$up
  elif git rev-parse --verify -q origin/cursor/unified-tip-d644 >/dev/null; then
    base=origin/cursor/unified-tip-d644
  else
    base=origin/main
  fi
fi
command -v cloc >/dev/null || { echo "cloc is required" >&2; exit 1; }
python3 scripts/pr-loc.py --check "$base"
