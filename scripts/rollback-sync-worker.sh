#!/usr/bin/env bash
# One-command rollback to the Worker that is live today.
# Stop the container writer first. This script does not deploy or touch DNS
# unless ELTON_GO=rollback.
set -euo pipefail
if [[ "${ELTON_GO:-}" != "rollback" ]]; then
  echo "refusing: set ELTON_GO=rollback after the container is stopped" >&2
  exit 2
fi
cd "$(dirname "$0")/../workers/sync"
npx wrangler rollback 023f524f --name zetteldraw-sync --message "rollback to pre-container sync worker"
