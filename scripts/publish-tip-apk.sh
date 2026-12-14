#!/usr/bin/env bash
# Publish the tip APK to the durable R2 tip mirror (required) and optionally GitHub.
#
# Tips are ONLY built/published from the `tip` branch. Other PRs merge into tip;
# never tip a feature branch alone. See docs/tip-branch.md and
# scripts/tip-required-commits.txt (ancestors checked below).
#
# Required:
#   TIP_TAG          e.g. v195
#   TIP_APK          path to debug-signed zetteldraw.apk (assembleDebug / app/debug.keystore)
# Optional:
#   TIP_ENV          path to env with TIP_BASE + TIP_TOKEN (default: store internal/cloudflare-tip.env)
#   GITHUB_TOKEN / GH_TOKEN  — if set and valid, also create/upload GitHub release asset
#   GITHUB_REPO      default GreatTA1998/zetteldraw
#
# PUT canonical keys (zetteldraw.apk, release.json, web-apk.ts), never /apk or /aab.
# TIP_BASE is the door Worker once TIP_TOKEN is set there. GET /apk and /aab are unchanged.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

branch="$(git -C "$REPO_ROOT" rev-parse --abbrev-ref HEAD)"
case "$branch" in
  tip|cursor/tip-436d|cursor/unified-tip-d644) ;;
  *)
    echo "error: tip APKs may only be published from tip or cursor/tip-436d (currently on $branch)" >&2
    exit 1
    ;;
esac
req_file="$SCRIPT_DIR/tip-required-commits.txt"
if [[ ! -f "$req_file" ]]; then
  echo "error: missing $req_file" >&2
  exit 1
fi
while read -r sha _rest; do
  [[ -z "${sha:-}" || "$sha" == \#* ]] && continue
  if ! git -C "$REPO_ROOT" merge-base --is-ancestor "$sha" HEAD; then
    echo "error: required tip commit $sha is not an ancestor of HEAD" >&2
    exit 1
  fi
done < "$req_file"
echo "tip branch + required commits ok"

TIP_TAG="${TIP_TAG:?TIP_TAG required (e.g. v195)}"
TIP_APK="${TIP_APK:?TIP_APK required}"
GITHUB_REPO="${GITHUB_REPO:-GreatTA1998/zetteldraw}"

if [[ ! -f "$TIP_APK" ]]; then
  echo "error: APK not found: $TIP_APK" >&2
  exit 1
fi

# Public bake-ins required for Google Sign-In on tip. Fail before upload if absent.
# (Committed BuildConfig defaults should embed these; this catches empty overrides.)
python3 - "$TIP_APK" <<'PY'
import sys, zipfile
apk = sys.argv[1]
need = [
    "569157136940-m8s278j4qdpu1cuo93hkunvu41b588mv.apps.googleusercontent.com",
    "https://zetteldraw.com",
]
with zipfile.ZipFile(apk) as z:
    blob = b"".join(z.read(n) for n in z.namelist() if n.endswith(".dex"))
missing = [s for s in need if s.encode() not in blob]
if b"zetteldraw-sync.eltonlin1998.workers.dev" in blob:
    missing.append("default sync URL still names the workers.dev host")
if missing:
    print("error: tip APK missing baked config (pass -P or rely on BuildConfig defaults):",
          ", ".join(missing), file=sys.stderr)
    sys.exit(1)
print("tip APK bake check ok:", ", ".join(need))
PY

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

load_env_file() {
  local f="$1"
  [[ -f "$f" ]] || return 1
  set -a
  # shellcheck disable=SC1090
  source "$f"
  set +a
  return 0
}

if [[ -n "${TIP_ENV:-}" ]]; then
  load_env_file "$TIP_ENV" || { echo "error: cannot load TIP_ENV=$TIP_ENV" >&2; exit 1; }
else
  for candidate in \
    "${REPO_ROOT}/internal/cloudflare-tip.env" \
    "/cursor/stores/bc-65adcff1-10e6-4fc6-8b8e-db1d02ee138c/internal/cloudflare-tip.env" \
    "/cursor/stores/self/internal/cloudflare-tip.env"
  do
    load_env_file "$candidate" && break || true
  done
fi

: "${TIP_BASE:?TIP_BASE required (from cloudflare-tip.env)}"
: "${TIP_TOKEN:?TIP_TOKEN required (from cloudflare-tip.env)}"
TIP_BASE="${TIP_BASE%/}"

SHA256="$(sha256sum "$TIP_APK" | awk '{print $1}')"
SIZE="$(wc -c < "$TIP_APK" | tr -d ' ')"
FILENAME="zetteldraw-${TIP_TAG}.apk"

echo "Uploading tip ${TIP_TAG} (${SIZE} bytes, sha256 ${SHA256}) → ${TIP_BASE}/zetteldraw.apk"

curl -sS -f -X PUT "${TIP_BASE}/zetteldraw.apk" \
  -H "Authorization: Bearer ${TIP_TOKEN}" \
  -H "Content-Type: application/vnd.android.package-archive" \
  -H "Content-Disposition: attachment; filename=\"${FILENAME}\"" \
  -H "x-zetteldraw-release: ${TIP_TAG}" \
  -H "x-zd-sha256: ${SHA256}" \
  --data-binary @"${TIP_APK}"
echo

META="$(python3 -c "import json; print(json.dumps({'tag':'''${TIP_TAG}''','sha256':'''${SHA256}''','filename':'''${FILENAME}''','size':${SIZE}}))")"
curl -sS -f -X PUT "${TIP_BASE}/release.json" \
  -H "Authorization: Bearer ${TIP_TOKEN}" \
  -H "Content-Type: application/json" \
  -H "x-zetteldraw-release: ${TIP_TAG}" \
  --data "${META}"
echo


# Keep Render's build-time apk.ts overlay in sync when shipping from this repo.
WEB_APK="${REPO_ROOT}/web/src/lib/apk.ts"
if [[ -f "$WEB_APK" ]]; then
  echo "Uploading web-apk.ts overlay"
  curl -sS -f -X PUT "${TIP_BASE}/web-apk.ts" \
    -H "Authorization: Bearer ${TIP_TOKEN}" \
    -H "Content-Type: text/plain; charset=utf-8" \
    --data-binary @"${WEB_APK}"
  echo
fi

echo "R2 tip mirror updated"
echo "Verify:"
echo "  curl -sS  ${TIP_BASE}/release.json"
echo "  curl -sSI ${TIP_BASE}/zetteldraw.apk | grep -i content-length"

# Optional GitHub dual-write
TOKEN="${GH_TOKEN:-${GITHUB_TOKEN:-}}"
if [[ -z "$TOKEN" ]]; then
  echo "GitHub dual-write skipped (no GITHUB_TOKEN/GH_TOKEN)."
  echo "Tip is live on R2; /apk uses the mirror first after the web cutover deploys."
  exit 0
fi

export GH_TOKEN="$TOKEN"
if ! gh api user >/dev/null 2>&1; then
  echo "GitHub dual-write skipped (token invalid/expired)."
  exit 0
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
cp "$TIP_APK" "$TMP_DIR/zetteldraw.apk"
cp "$TIP_APK" "$TMP_DIR/$FILENAME"

if gh release view "$TIP_TAG" --repo "$GITHUB_REPO" >/dev/null 2>&1; then
  gh release upload "$TIP_TAG" --repo "$GITHUB_REPO" "$TMP_DIR/zetteldraw.apk#zetteldraw.apk" --clobber
  gh release upload "$TIP_TAG" --repo "$GITHUB_REPO" "$TMP_DIR/$FILENAME#$FILENAME" --clobber || true
else
  gh release create "$TIP_TAG" --repo "$GITHUB_REPO" \
    --title "$TIP_TAG" \
    --notes "Tip $TIP_TAG" \
    "$TMP_DIR/zetteldraw.apk#zetteldraw.apk" \
    "$TMP_DIR/$FILENAME#$FILENAME"
fi

echo "GitHub release $TIP_TAG updated on $GITHUB_REPO"
