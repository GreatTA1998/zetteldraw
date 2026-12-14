#!/usr/bin/env bash
# Run after a Fly deploy. If smoke fails and FLY_ROLLBACK_IMAGE is set and
# flyctl is installed, redeploy that image. This repository does not deploy Fly.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
if ! node "$root/scripts/smoke/web.mjs"; then
  if [[ -n "${FLY_ROLLBACK_IMAGE:-}" ]] && command -v flyctl >/dev/null; then
    echo "smoke failed; deploying $FLY_ROLLBACK_IMAGE"
    flyctl deploy --app zetteldraw-sync --image "$FLY_ROLLBACK_IMAGE"
  else
    echo "smoke failed. Roll Fly back to the previous image, then rerun this script."
  fi
  exit 1
fi
