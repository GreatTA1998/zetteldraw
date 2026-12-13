#!/bin/sh
# Run this before opening a pull request. Paste the output into the PR body.
# Usage: scripts/pre-pr-loc.sh <pr-base>
set -eu
base=${1:-}
if [ -z "$base" ]; then
  echo "usage: scripts/pre-pr-loc.sh <pr-base>" >&2
  exit 2
fi
command -v cloc >/dev/null || { echo "cloc is required" >&2; exit 1; }
cd "$(dirname "$0")/.."
python3 scripts/pr-loc.py --check "$base"
