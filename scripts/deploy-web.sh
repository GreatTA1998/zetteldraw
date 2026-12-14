#!/usr/bin/env bash
# Build the web app and deploy it as zetteldraw-door-preview.
# Does not change zone routes or custom domains. zetteldraw.com stays on that Worker.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
if [ -z "${CLOUDFLARE_API_TOKEN:-}" ]; then
  echo "CLOUDFLARE_API_TOKEN is not set" >&2
  exit 1
fi

domains=$(curl -fsS "https://api.cloudflare.com/client/v4/accounts/${CLOUDFLARE_ACCOUNT_ID:-abd177cb8ee1f48845eb1df2cc244060}/workers/domains?per_page=50" \
  -H "Authorization: Bearer ${CLOUDFLARE_API_TOKEN}")
DOMAINS="$domains" node -e '
  const rows = JSON.parse(process.env.DOMAINS).result || [];
  for (const host of ["zetteldraw.com", "www.zetteldraw.com"]) {
    const row = rows.find((d) => d.hostname === host);
    if (!row || row.service !== "zetteldraw-door-preview") {
      console.error(host + " is not on zetteldraw-door-preview");
      process.exit(1);
    }
  }
'

prev=$(cd "$root/web" && npx wrangler deployments list --name zetteldraw-door-preview --json | node -e '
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

cd "$root/web"
npm run build:cloudflare
npx wrangler deploy -c "$root/workers/door/wrangler.jsonc"

apk=$(curl -sS -o /tmp/zd-deploy-apk -w "%{http_code} %{size_download}" -A "Mozilla/5.0 (Linux; Android 13) Chrome/120.0.0.0 Mobile" https://zetteldraw.com/apk)
aab=$(curl -sS -o /tmp/zd-deploy-aab -w "%{http_code} %{size_download}" -A "Mozilla/5.0 (Linux; Android 13) Chrome/120.0.0.0 Mobile" https://zetteldraw.com/aab)
session=$(curl -sS https://zetteldraw.com/api/session)
echo "apk $apk"
echo "aab $aab"
echo "session $session"
apk_code=${apk%% *}
aab_code=${aab%% *}
if [ "$apk_code" != 200 ] || [ "$aab_code" != 200 ] || ! printf '%s' "$session" | grep -q '"google":true'; then
  echo "deploy check failed; rolling back door to $prev" >&2
  (cd "$root/web" && npx wrangler rollback "$prev" --name zetteldraw-door-preview --yes -m "door deploy check failed")
  exit 1
fi
