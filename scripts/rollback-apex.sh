#!/usr/bin/env bash
# One command to put zetteldraw.com back on zetteldraw-web.
# The live Worker is zetteldraw. This restore still uses the recorded snapshot.
# snapshot  record the live Worker version, routes, and custom domains
# check     confirm the snapshot still matches live state; change nothing
# --dry-run print the restore actions; change nothing
# (no args) restore the snapshot: previous zetteldraw-web version, routes, domains
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
state=${ZD_APEX_SNAPSHOT:-/tmp/zetteldraw-apex-snapshot.json}
zone_name=zetteldraw.com
account_hint=abd177cb8ee1f48845eb1df2cc244060

if [ -z "${CLOUDFLARE_API_TOKEN:-}" ]; then
  echo "CLOUDFLARE_API_TOKEN is not set" >&2
  exit 1
fi

api() {
  local method=$1 path=$2
  shift 2
  curl -fsS -X "$method" "https://api.cloudflare.com/client/v4${path}" \
    -H "Authorization: Bearer ${CLOUDFLARE_API_TOKEN}" \
    -H "Content-Type: application/json" \
    "$@"
}

account_id() {
  if [ -n "${CLOUDFLARE_ACCOUNT_ID:-}" ]; then
    printf '%s\n' "$CLOUDFLARE_ACCOUNT_ID"
    return
  fi
  printf '%s\n' "$account_hint"
}

zone_id() {
  api GET "/zones?name=${zone_name}" | node -e '
    let s = "";
    process.stdin.on("data", (d) => { s += d; });
    process.stdin.on("end", () => {
      const body = JSON.parse(s);
      const id = body.result?.[0]?.id;
      if (!id) process.exit(1);
      process.stdout.write(id);
    });
  '
}

current_web_version() {
  (cd "$root/web" && npx wrangler deployments list --name zetteldraw-web --json) | node -e '
    let s = "";
    process.stdin.on("data", (d) => { s += d; });
    process.stdin.on("end", () => {
      const rows = JSON.parse(s);
      const last = rows[rows.length - 1];
      const id = last?.versions?.[0]?.version_id;
      if (!id) process.exit(1);
      process.stdout.write(id);
    });
  '
}

write_snapshot() {
  local account zone version routes domains
  account=$(account_id)
  zone=$(zone_id)
  version=$(current_web_version)
  routes=$(api GET "/zones/${zone}/workers/routes")
  domains=$(api GET "/accounts/${account}/workers/domains?per_page=50")
  ACCOUNT="$account" ZONE="$zone" VERSION="$version" ROUTES="$routes" DOMAINS="$domains" STATE="$state" node -e '
    const fs = require("fs");
    const routes = JSON.parse(process.env.ROUTES).result.map((r) => ({
      id: r.id, pattern: r.pattern, script: r.script,
    }));
    const domains = JSON.parse(process.env.DOMAINS).result
      .filter((d) => d.zone_name === "zetteldraw.com")
      .map((d) => ({
        id: d.id, hostname: d.hostname, service: d.service, zone_id: d.zone_id,
        zone_name: d.zone_name, enabled: d.enabled, previews_enabled: d.previews_enabled,
      }));
    const snap = {
      account: process.env.ACCOUNT,
      zone: process.env.ZONE,
      webVersion: process.env.VERSION,
      routes,
      domains,
    };
    fs.writeFileSync(process.env.STATE, JSON.stringify(snap, null, 2) + "\n");
    console.log("snapshot " + process.env.STATE);
    console.log("web version " + snap.webVersion);
    for (const route of snap.routes) console.log("route " + route.pattern + " -> " + route.script);
    for (const domain of snap.domains) console.log("domain " + domain.hostname + " -> " + domain.service);
  '
}

live_state() {
  local account zone version routes domains
  account=$(account_id)
  zone=$(zone_id)
  version=$(current_web_version)
  routes=$(api GET "/zones/${zone}/workers/routes")
  domains=$(api GET "/accounts/${account}/workers/domains?per_page=50")
  ACCOUNT="$account" ZONE="$zone" VERSION="$version" ROUTES="$routes" DOMAINS="$domains" node -e '
    const routes = JSON.parse(process.env.ROUTES).result.map((r) => ({
      id: r.id, pattern: r.pattern, script: r.script,
    }));
    const domains = JSON.parse(process.env.DOMAINS).result
      .filter((d) => d.zone_name === "zetteldraw.com")
      .map((d) => ({
        id: d.id, hostname: d.hostname, service: d.service, zone_id: d.zone_id,
        zone_name: d.zone_name, enabled: d.enabled, previews_enabled: d.previews_enabled,
      }));
    process.stdout.write(JSON.stringify({
      account: process.env.ACCOUNT,
      zone: process.env.ZONE,
      webVersion: process.env.VERSION,
      routes,
      domains,
    }));
  '
}

check_snapshot() {
  if [ ! -f "$state" ]; then
    echo "no snapshot at $state" >&2
    exit 1
  fi
  local live
  live=$(live_state)
  SNAP="$state" LIVE="$live" node -e '
    const fs = require("fs");
    const snap = JSON.parse(fs.readFileSync(process.env.SNAP, "utf8"));
    const live = JSON.parse(process.env.LIVE);
    const diffs = [];
    if (snap.webVersion !== live.webVersion) diffs.push("web version " + live.webVersion + " != " + snap.webVersion);
    const key = (rows, field) => rows.map((r) => r[field] + "=" + (r.script || r.service)).sort().join("|");
    if (key(snap.routes, "pattern") !== key(live.routes, "pattern")) diffs.push("routes differ");
    if (key(snap.domains, "hostname") !== key(live.domains, "hostname")) diffs.push("domains differ");
    if (diffs.length) {
      for (const diff of diffs) console.error(diff);
      process.exit(1);
    }
    console.log("snapshot matches live state");
    console.log("web version " + live.webVersion);
  '
}

restore() {
  local dry=${1:-}
  if [ ! -f "$state" ]; then
    echo "no snapshot at $state" >&2
    exit 1
  fi
  SNAP="$state" DRY="$dry" node -e '
    const fs = require("fs");
    const snap = JSON.parse(fs.readFileSync(process.env.SNAP, "utf8"));
    console.log((process.env.DRY ? "dry-run " : "") + "restore web version " + snap.webVersion);
    for (const route of snap.routes) console.log((process.env.DRY ? "dry-run " : "") + "route " + route.pattern + " -> " + route.script);
    for (const domain of snap.domains) console.log((process.env.DRY ? "dry-run " : "") + "domain " + domain.hostname + " -> " + domain.service);
  '
  if [ -n "$dry" ]; then
    return
  fi

  local account zone
  account=$(account_id)
  zone=$(zone_id)

  # Domains first, so the hostname is back on zetteldraw-web before anything else.
  SNAP="$state" ACCOUNT="$account" node -e '
    const fs = require("fs");
    const snap = JSON.parse(fs.readFileSync(process.env.SNAP, "utf8"));
    const token = process.env.CLOUDFLARE_API_TOKEN;
    (async () => {
      for (const domain of snap.domains) {
        const res = await fetch("https://api.cloudflare.com/client/v4/accounts/" + process.env.ACCOUNT + "/workers/domains", {
          method: "PUT",
          headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
          body: JSON.stringify({
            hostname: domain.hostname,
            service: domain.service,
            zone_id: domain.zone_id,
            enabled: domain.enabled,
            previews_enabled: domain.previews_enabled,
            override_existing_origin: true,
          }),
        });
        const body = await res.json();
        if (!res.ok || body.success === false) {
          console.error("domain restore failed for " + domain.hostname);
          process.exit(1);
        }
        console.log("domain " + domain.hostname + " -> " + body.result.service);
      }
    })().catch((err) => { console.error(err); process.exit(1); });
  '

  # Routes: restore snapshotted patterns, and delete routes added after the snapshot.
  local live_routes
  live_routes=$(api GET "/zones/${zone}/workers/routes")
  SNAP="$state" ZONE="$zone" LIVE="$live_routes" node -e '
    const fs = require("fs");
    const snap = JSON.parse(fs.readFileSync(process.env.SNAP, "utf8"));
    const live = JSON.parse(process.env.LIVE).result;
    const token = process.env.CLOUDFLARE_API_TOKEN;
    const zone = process.env.ZONE;
    const wanted = new Map(snap.routes.map((r) => [r.pattern, r]));
    (async () => {
      for (const route of live) {
        if (!wanted.has(route.pattern)) {
          const res = await fetch("https://api.cloudflare.com/client/v4/zones/" + zone + "/workers/routes/" + route.id, {
            method: "DELETE",
            headers: { Authorization: "Bearer " + token },
          });
          const body = await res.json();
          if (!res.ok || body.success === false) {
            console.error("failed to delete extra route " + route.pattern);
            process.exit(1);
          }
          console.log("deleted extra route " + route.pattern);
        }
      }
      for (const route of snap.routes) {
        const current = live.find((r) => r.pattern === route.pattern);
        if (current && current.script === route.script) {
          console.log("route " + route.pattern + " already " + route.script);
          continue;
        }
        const id = current?.id || route.id;
        const res = await fetch("https://api.cloudflare.com/client/v4/zones/" + zone + "/workers/routes/" + id, {
          method: "PUT",
          headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" },
          body: JSON.stringify({ pattern: route.pattern, script: route.script }),
        });
        const body = await res.json();
        if (!res.ok || body.success === false) {
          console.error("route restore failed for " + route.pattern);
          process.exit(1);
        }
        console.log("route " + route.pattern + " -> " + body.result.script);
      }
    })().catch((err) => { console.error(err); process.exit(1); });
  '

  local current
  current=$(current_web_version)
  local wanted
  wanted=$(SNAP="$state" node -e 'process.stdout.write(JSON.parse(require("fs").readFileSync(process.env.SNAP, "utf8")).webVersion)')
  if [ "$current" = "$wanted" ]; then
    echo "web version already $wanted"
  else
    (cd "$root/web" && npx wrangler rollback "$wanted" --name zetteldraw-web --yes -m "apex rollback")
  fi
  check_snapshot
}

cmd=${1:-restore}
case "$cmd" in
  snapshot) write_snapshot ;;
  check) check_snapshot ;;
  --dry-run) restore dry ;;
  restore) restore ;;
  *)
    echo "usage: scripts/rollback-apex.sh [snapshot|check|--dry-run]" >&2
    exit 1
    ;;
esac
