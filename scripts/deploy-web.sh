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
npm run deploy:cloudflare
cd "$root"
npm run build --prefix shared/zdl >/dev/null
if ! node scripts/smoke/web.mjs; then
  echo "smoke failed; rolling back to $prev"
  (cd "$root/web" && npx wrangler rollback "$prev" --name zetteldraw-web --yes -m "smoke failed")
  exit 1
fi
