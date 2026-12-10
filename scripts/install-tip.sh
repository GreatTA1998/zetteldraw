#!/usr/bin/env bash
# Fetch the live tip APK and install-over on a connected Boox (USB or wireless adb).
# Same cert as assembleDebug / app/debug.keystore — preserves local data.
set -euo pipefail

TIP_URL="${TIP_URL:-https://zetteldraw.com/apk/zetteldraw.apk}"
EXPECT_SHA1="${EXPECT_SHA1:-990ad2bc142ae3613d08ccb72d6faac7a70bc073}"
OUT="${TMPDIR:-/tmp}/zetteldraw-tip.apk"

need() { command -v "$1" >/dev/null || { echo "need $1 in PATH" >&2; exit 1; }; }
need curl
need adb

if ! adb get-state >/dev/null 2>&1; then
  echo "no adb device. Enable Boox USB Debug Mode, then either:" >&2
  echo "  USB: plug in and accept the RSA prompt" >&2
  echo "  Wi-Fi (after one USB): adb tcpip 5555 && adb connect <boox-ip>:5555" >&2
  exit 1
fi

curl -fsSL -o "$OUT" "$TIP_URL"
bytes=$(wc -c <"$OUT" | tr -d ' ')
[[ "$bytes" -gt 1000000 ]] || { echo "download too small ($bytes B) from $TIP_URL" >&2; exit 1; }

if command -v apksigner >/dev/null; then
  got=$(apksigner verify --print-certs "$OUT" 2>/dev/null | awk -F': ' '/SHA-1 digest:/{print tolower($2); exit}')
  got="${got//:/}"
  expect="${EXPECT_SHA1//:/}"
  expect=$(printf %s "$expect" | tr "A-Z" "a-z")
  [[ "$got" == "$expect" ]] || {
    echo "refusing install: tip cert SHA-1 is ${got:-missing}, expected $EXPECT_SHA1" >&2
    exit 1
  }
fi

adb install -r "$OUT"
tag=$(curl -fsSI "$TIP_URL" | awk -F': ' 'tolower($1)=="x-zetteldraw-release"{gsub(/\r/,"",$2); print $2; exit}')
echo "install-over ok${tag:+ ($tag)} — $bytes bytes → $OUT"
