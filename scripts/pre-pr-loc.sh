#!/bin/sh
# Print the net LOC report and fail when production net is above +5
# without a commit trailer "LOC-OK: reason".
# Usage: scripts/pre-pr-loc.sh [pr-base]
set -eu
cd "$(dirname "$0")/.."
base=${1:-${PR_LOC_BASE:-origin/main}}
command -v cloc >/dev/null || { echo "cloc is required" >&2; exit 1; }
python3 scripts/pr-loc.py --check "$base"
