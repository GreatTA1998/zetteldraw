#!/usr/bin/env bash
# Read-only: recent POST /sync/diag rows from Postgres (Supabase).
#
# Usage:
#   SOURCE=/path/to/internal/supabase.env ./scripts/query-sync-diag.sh
#   LIMIT=50 USER_ID=<google-sub> ./scripts/query-sync-diag.sh
#
# Prefer DATABASE_URL_POOLER (IPv4). Uses workers/sync's `postgres` package.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
STORE_ENV="${SOURCE:-}"
if [[ -z "$STORE_ENV" ]]; then
  for cand in \
    "/cursor/stores/self/internal/supabase.env" \
    "$REPO_ROOT/../../stores/self/internal/supabase.env"; do
    if [[ -f "$cand" ]]; then STORE_ENV="$cand"; break; fi
  done
fi
if [[ -z "${STORE_ENV:-}" || ! -f "$STORE_ENV" ]]; then
  echo "error: set SOURCE=…/supabase.env (needs DATABASE_URL_POOLER or DATABASE_URL)" >&2
  exit 1
fi
# shellcheck disable=SC1090
set -a; source "$STORE_ENV"; set +a
DBURL="${DATABASE_URL_POOLER:-${DATABASE_URL:-}}"
: "${DBURL:?DATABASE_URL or DATABASE_URL_POOLER missing in $STORE_ENV}"

LIMIT="${LIMIT:-30}"
USER_FILTER="${USER_ID:-}"
DEVICE_FILTER="${DEVICE_ID:-}"

escape() { printf %s "$1" | sed "s/'/''/g"; }

SQL="SELECT id, created_at AT TIME ZONE 'UTC' AS created_utc,
            user_id, device_id, app_version, launch_id, phase,
            last_error, counts, bytes, elapsed_ms, door,
            left(coalesce(body,''), 200) AS body_head
     FROM sync_diag"
WHERE=""
if [[ -n "$USER_FILTER" ]]; then
  WHERE=" WHERE user_id = '$(escape "$USER_FILTER")'"
fi
if [[ -n "$DEVICE_FILTER" ]]; then
  if [[ -n "$WHERE" ]]; then WHERE="$WHERE AND"; else WHERE=" WHERE"; fi
  WHERE="$WHERE device_id = '$(escape "$DEVICE_FILTER")'"
fi
SQL="$SQL$WHERE ORDER BY created_at DESC LIMIT ${LIMIT};"

SYNC_DIR="$REPO_ROOT/workers/sync"
if [[ ! -d "$SYNC_DIR/node_modules/postgres" ]]; then
  (cd "$SYNC_DIR" && npm ci --silent)
fi

cd "$SYNC_DIR"
DBURL="$DBURL" SQL="$SQL" node --input-type=module <<'JS'
import dns from "dns";
import postgres from "postgres";
dns.setDefaultResultOrder("ipv4first");
const sql = postgres(process.env.DBURL, { prepare: false, max: 1, ssl: "require" });
const rows = await sql.unsafe(process.env.SQL);
for (const r of rows) {
  const o = { ...r };
  if (o.created_utc?.toISOString) o.created_utc = o.created_utc.toISOString();
  console.log(JSON.stringify(o));
}
if (!rows.length) console.error("(no sync_diag rows)");
await sql.end({ timeout: 2 });
JS
