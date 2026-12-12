#!/usr/bin/env bash
# Read-only: latest POST /sync/diag rows, optionally tailed by device.
#
# Usage:
#   SOURCE=/path/to/internal/supabase.env ./scripts/read-device-logs.sh
#   DEVICE_ID=<id> LIMIT=50 ./scripts/read-device-logs.sh
#   FOLLOW=1 DEVICE_ID=<id> ./scripts/read-device-logs.sh
#   USER_ID=<google-sub> ./scripts/read-device-logs.sh
#
# Prefers DATABASE_URL_POOLER (IPv4). Uses workers/sync's `postgres` package.
# Prints one JSON object per row, newest first unless FOLLOW=1 (oldest of the
# new page first, then polls). Body is the full stored text, not a 200-char head.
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

LIMIT="${LIMIT:-40}"
USER_FILTER="${USER_ID:-}"
DEVICE_FILTER="${DEVICE_ID:-}"
FOLLOW="${FOLLOW:-0}"
AFTER_ID="${AFTER_ID:-0}"
[[ "$LIMIT" =~ ^[0-9]+$ ]] || { echo "error: LIMIT must be an integer" >&2; exit 1; }
[[ "$AFTER_ID" =~ ^[0-9]+$ ]] || { echo "error: AFTER_ID must be an integer" >&2; exit 1; }

escape() { printf %s "$1" | sed "s/'/''/g"; }

where() {
  local w=""
  if [[ -n "$USER_FILTER" ]]; then
    w=" WHERE user_id = '$(escape "$USER_FILTER")'"
  fi
  if [[ -n "$DEVICE_FILTER" ]]; then
    if [[ -n "$w" ]]; then w="$w AND"; else w=" WHERE"; fi
    w="$w device_id = '$(escape "$DEVICE_FILTER")'"
  fi
  if [[ "$FOLLOW" == "1" && "$AFTER_ID" != "0" ]]; then
    if [[ -n "$w" ]]; then w="$w AND"; else w=" WHERE"; fi
    w="$w id > ${AFTER_ID}"
  fi
  printf %s "$w"
}

order() {
  if [[ "$FOLLOW" == "1" ]]; then
    printf %s " ORDER BY id ASC LIMIT ${LIMIT};"
  else
    printf %s " ORDER BY created_at DESC LIMIT ${LIMIT};"
  fi
}

SYNC_DIR="$REPO_ROOT/workers/sync"
if [[ ! -d "$SYNC_DIR/node_modules/postgres" ]]; then
  (cd "$SYNC_DIR" && npm ci --silent)
fi

query() {
  local sql="SELECT id, created_at AT TIME ZONE 'UTC' AS created_utc,
            user_id, device_id, app_version, launch_id, phase,
            last_error, counts, bytes, elapsed_ms, door, body
     FROM sync_diag$(where)$(order)"
  cd "$SYNC_DIR"
  DBURL="$DBURL" SQL="$sql" node --input-type=module <<'JS'
import dns from "dns";
import postgres from "postgres";
dns.setDefaultResultOrder("ipv4first");
const sql = postgres(process.env.DBURL, { prepare: false, max: 1, ssl: "require" });
const rows = await sql.unsafe(process.env.SQL);
let maxId = 0;
for (const r of rows) {
  const o = { ...r };
  if (o.created_utc?.toISOString) o.created_utc = o.created_utc.toISOString();
  if (typeof o.id === "number" && o.id > maxId) maxId = o.id;
  else if (o.id != null && Number(o.id) > maxId) maxId = Number(o.id);
  console.log(JSON.stringify(o));
}
if (!rows.length && process.env.FOLLOW !== "1") console.error("(no sync_diag rows)");
console.error("MAX_ID=" + maxId);
await sql.end({ timeout: 2 });
JS
}

if [[ "$FOLLOW" != "1" ]]; then
  query
  exit 0
fi

while true; do
  err="$(mktemp)"
  query 2>"$err"
  max="$(sed -n 's/^MAX_ID=//p' "$err" | tail -1)"
  cat "$err" | grep -v '^MAX_ID=' >&2 || true
  rm -f "$err"
  if [[ -n "${max:-}" && "$max" != "0" ]]; then
    AFTER_ID="$max"
  fi
  sleep "${FOLLOW_SEC:-5}"
done
