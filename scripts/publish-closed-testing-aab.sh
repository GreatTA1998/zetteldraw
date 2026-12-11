#!/usr/bin/env bash
# Build (or reuse) an unsigned Play AAB, upload to the tip R2 mirror (versioned
# + always-latest /aab), and print the short Grok handoff prompt.
#
# Does NOT touch tip APK keys, /apk, or release.json.
# User link after web cutover: https://zetteldraw.com/aab
#
# Optional:
#   AAB_PATH     existing unsigned AAB (skips :app:bundleRelease)
#   TIP_ENV      env with TIP_BASE + TIP_TOKEN (default: store cloudflare-tip.env)
#   BUNDLETOOL   path to bundletool-all-*.jar (else downloads once to /tmp)
set -euo pipefail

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

if [[ -n "${AAB_PATH:-}" ]]; then
  AAB="$AAB_PATH"
else
  # Unsigned when none of the four ZETTELDRAW_* signing env vars are set.
  (cd "$REPO_ROOT" && ./gradlew :app:bundleRelease)
  AAB="$REPO_ROOT/app/build/outputs/bundle/release/app-release.aab"
fi

[[ -f "$AAB" ]] || { echo "error: AAB not found: $AAB" >&2; exit 1; }

ensure_bundletool() {
  if [[ -n "${BUNDLETOOL:-}" && -f "$BUNDLETOOL" ]]; then
    echo "$BUNDLETOOL"
    return
  fi
  local jar="/tmp/bundletool-all-1.17.2.jar"
  if [[ ! -f "$jar" ]]; then
    curl -fsSL -o "$jar" \
      "https://github.com/google/bundletool/releases/download/1.17.2/bundletool-all-1.17.2.jar"
  fi
  echo "$jar"
}

put_aab() {
  local key="$1"
  local filename="$2"
  curl -sS -f -X PUT "${TIP_BASE}/${key}" \
    -H "Authorization: Bearer ${TIP_TOKEN}" \
    -H "Content-Type: application/octet-stream" \
    -H "Content-Disposition: attachment; filename=\"${filename}\"" \
    -H "x-zetteldraw-release: v${VERSION_CODE}" \
    -H "x-zd-sha256: ${SHA256}" \
    --data-binary @"${AAB}"
  echo
}

BT="$(ensure_bundletool)"
VERSION_CODE="$(java -jar "$BT" dump manifest --bundle="$AAB" \
  | sed -n 's/.*android:versionCode="\([0-9]*\)".*/\1/p' | head -1)"
[[ -n "$VERSION_CODE" ]] || { echo "error: could not read versionCode from AAB" >&2; exit 1; }
if (( VERSION_CODE < 256 )); then
  echo "error: versionCode $VERSION_CODE < 256 (Play closed testing already has v255)" >&2
  exit 1
fi

SHA256="$(sha256sum "$AAB" | awk '{print $1}')"
SIZE="$(wc -c < "$AAB" | tr -d ' ')"
VERSIONED_KEY="closed-testing/zetteldraw-v${VERSION_CODE}-unsigned.aab"
LATEST_KEY="closed-testing-unsigned.aab"
FILENAME="zetteldraw-v${VERSION_CODE}-unsigned.aab"
USER_URL="https://zetteldraw.com/aab"

echo "Uploading closed-testing AAB v${VERSION_CODE} (${SIZE} bytes, sha256 ${SHA256})"

# Add-then-cutover: versioned object first, then always-latest (what /aab serves).
echo "  → ${TIP_BASE}/${VERSIONED_KEY}"
put_aab "$VERSIONED_KEY" "$FILENAME"
echo "  → ${TIP_BASE}/${LATEST_KEY}  (/aab)"
put_aab "$LATEST_KEY" "zetteldraw-closed-testing-unsigned.aab"

# Internal sanity check (not part of the Grok prompt).
GOT="$(curl -fsSL "${TIP_BASE}/aab" | sha256sum | awk '{print $1}')"
if [[ "$GOT" != "$SHA256" ]]; then
  echo "error: /aab sha256 mismatch (got $GOT want $SHA256)" >&2
  exit 1
fi

echo "Public URL:  ${USER_URL}"
echo "Mirror /aab: ${TIP_BASE}/aab"
echo "sha256:      ${SHA256}  (internal)"
echo "versionCode: ${VERSION_CODE}"
echo
echo "Grok prompt:"
echo "Download https://zetteldraw.com/aab, sign it with the EB:2D keystore, upload to Closed testing Alpha (proceed anyway on hiddenapibypass), and tell me the versionCode."
