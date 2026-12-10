#!/usr/bin/env bash
# Smoke: install emulator debug APK, enable page-record flag, launch, pull any
# MP4 under the app's page-record dir after a host-driven export via am instrument
# is unavailable — so this script documents the manual/UI path and can pull
# artifacts after computerUse / UI export.
#
# Usage (from repo root, with AVD up):
#   ZD_REPO=$PWD bash /cursor/stores/.../scripts/emulator-up.sh   # or reuse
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

# Enable experimental flag (SharedPreferences XML).
"$ADB" shell "run-as $PKG mkdir -p /data/data/$PKG/shared_prefs" || true
"$ADB" shell "run-as $PKG sh -c 'cat > /data/data/$PKG/shared_prefs/page-record.xml <<EOF
<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\" ?>
<map>
  <boolean name=\"experimental_enabled\" value=\"true\" />
</map>
EOF'"

"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/.CanvasActivity"
sleep 3

# Pull any existing page-record outputs (after UI export / unit dump).
mkdir -p "$OUT/pulled"
"$ADB" shell "run-as $PKG ls -la /data/data/$PKG/files/page-record" >"$OUT/listing.txt" 2>&1 || true
"$ADB" shell "run-as $PKG sh -c 'cd /data/data/$PKG/files/page-record && tar cf - .' 2>/dev/null" \
  | tar xf - -C "$OUT/pulled" 2>/dev/null || true

echo "smoke prefs enabled; listing:" | tee "$OUT/summary.md"
cat "$OUT/listing.txt" | tee -a "$OUT/summary.md"
echo "pulled → $OUT/pulled" | tee -a "$OUT/summary.md"
echo "Next: Settings → enable already on; page ⋮ → Export page video" | tee -a "$OUT/summary.md"
echo "Store docs: $STORE/docs/emulator-debug-setup.md" | tee -a "$OUT/summary.md"
