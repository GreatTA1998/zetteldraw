#!/usr/bin/env bash
# Smoke: install emulator debug APK, launch, pull any MP4 under the app's
# page-record dir after UI Record → Stop (or debug --ez zd_page_record_smoke).
#
# Usage (from repo root, with AVD up):
#   bash scripts/emulator-page-record-smoke.sh [--build] [--out DIR]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STORE="${ZD_STORE:-/cursor/stores/bc-65adcff1-10e6-4fc6-8b8e-db1d02ee138c}"
OUT="${ZD_OUT:-/tmp/zd-page-record-smoke}"
PKG=com.zetteldraw.penpoc
BUILD=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --build) BUILD=1; shift ;;
    --out) OUT="$2"; shift 2 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

mkdir -p "$OUT"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"

if [[ "$BUILD" == 1 ]]; then
  (cd "$REPO_ROOT" && ./gradlew :app:assembleDebug -Pzetteldraw.emulator)
fi

APK="$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK" ]]; then
  echo "error: missing $APK (pass --build)" >&2
  exit 1
fi

"$ADB" wait-for-device
"$ADB" install -r -t "$APK"

"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/.CanvasActivity"
sleep 3

mkdir -p "$OUT/pulled"
"$ADB" shell "run-as $PKG ls -la /data/data/$PKG/files/page-record" >"$OUT/listing.txt" 2>&1 || true
"$ADB" shell "run-as $PKG sh -c 'cd /data/data/$PKG/files/page-record && tar cf - .' 2>/dev/null" \
  | tar xf - -C "$OUT/pulled" 2>/dev/null || true

echo "smoke installed; listing:" | tee "$OUT/summary.md"
cat "$OUT/listing.txt" | tee -a "$OUT/summary.md"
echo "pulled → $OUT/pulled" | tee -a "$OUT/summary.md"
echo "Next: page chrome Record → draw → Stop (share sheet)" | tee -a "$OUT/summary.md"
echo "Store docs: $STORE/docs/emulator-debug-setup.md" | tee -a "$OUT/summary.md"
