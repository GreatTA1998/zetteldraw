#!/usr/bin/env bash
# Build, deploy zetteldraw-web, run the throwaway smoke, and roll back on failure.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root/web"
prev=$(npx wrangler deployments list --name zetteldraw-web --json | node -e '
let s = "";
process.stdin.on("data", (d) => { s += d; });
process.stdin.on("end", () => {
  const rows = JSON.parse(s);
  const last = rows[rows.length - 1];
  if (!last?.versions?.[0]?.version_id) process.exit(1);
  console.log(last.versions[0].version_id);
});
')
echo "rollback version $prev"
npm run build:cloudflare
preview_port=44117
origin_port=44119
npx wrangler dev --local --ip 127.0.0.1 --port "$preview_port" > /tmp/zd-matrix-preview.log 2>&1 &
preview_pid=$!
ZD_PREVIEW_PORT="$origin_port" ZD_PREVIEW_UI="http://127.0.0.1:${preview_port}" node "$root/scripts/smoke/preview-origin.mjs" > /tmp/zd-matrix-origin.log 2>&1 &
origin_pid=$!
cleanup() {
  kill "$preview_pid" "$origin_pid" 2>/dev/null || true
  pkill -f "wrangler dev --local --ip 127.0.0.1 --port ${preview_port}" 2>/dev/null || true
}
trap cleanup EXIT
ready=""
for _ in $(seq 1 60); do
  if curl -fsS -o /dev/null "http://127.0.0.1:${preview_port}/api/session" && curl -fsS -o /dev/null "http://127.0.0.1:${origin_port}/api/session"; then ready=1; break; fi
  sleep 1
done
if [ -z "$ready" ]; then
  echo "preview origin did not start"
  tail -20 /tmp/zd-matrix-preview.log /tmp/zd-matrix-origin.log
  exit 1
fi
cd "$root"
export ZD_SMOKE_ORIGIN="http://127.0.0.1:${origin_port}"
ZD_SMOKE_SEED_ONLY=1 node scripts/smoke/web.mjs
node scripts/smoke/engine-parity.mjs
node scripts/smoke/matrix.mjs
unset ZD_SMOKE_ORIGIN
cd "$root/web"
npx opennextjs-cloudflare deploy
cd "$root"
if ! node scripts/smoke/web.mjs || ! node scripts/smoke/web.mjs; then
  echo "smoke failed; rolling back to $prev"
  (cd "$root/web" && npx wrangler rollback "$prev" --name zetteldraw-web --yes -m "smoke failed")
  exit 1
fi
