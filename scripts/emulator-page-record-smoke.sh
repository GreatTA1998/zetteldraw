#!/usr/bin/env bash
# Smoke: install emulator debug APK, grant mic, run page-record smoke intent,
# pull MP4s, ffprobe audio, reject synthetic 660 Hz tone residue.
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

mkdir -p "$OUT/pulled" "$OUT/media"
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
"$ADB" shell pm grant "$PKG" android.permission.RECORD_AUDIO || true

"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/.CanvasActivity" --ez zd_page_record_smoke true
# Encode can take a while on TCG.
sleep 25

"$ADB" shell "run-as $PKG ls -la /data/data/$PKG/files/page-record" >"$OUT/listing.txt" 2>&1 || true
"$ADB" shell "run-as $PKG sh -c 'cd /data/data/$PKG/files/page-record && tar cf - .' 2>/dev/null" \
  | tar xf - -C "$OUT/pulled" 2>/dev/null || true

{
  echo "# page-record smoke"
  echo
  echo "## listing"
  cat "$OUT/listing.txt"
  echo
  echo "## ffprobe"
} >"$OUT/summary.md"

AUDIO_OK=0
SYNTH_HIT=0
shopt -s nullglob
for mp4 in "$OUT"/pulled/*/*.mp4 "$OUT"/pulled/*.mp4; do
  [[ -f "$mp4" ]] || continue
  base=$(basename "$mp4")
  echo "### $base" | tee -a "$OUT/summary.md"
  ffprobe -hide_banner -show_streams -of json "$mp4" >"$OUT/media/${base}.ffprobe.json" 2>/dev/null || true
  if rg -q '"codec_type": "audio"' "$OUT/media/${base}.ffprobe.json" 2>/dev/null; then
    AUDIO_OK=1
    echo "audio track: yes" | tee -a "$OUT/summary.md"
  else
    echo "audio track: no (silent ok for anim/deny)" | tee -a "$OUT/summary.md"
  fi
  # Extract mono PCM and look for old synthetic 660 Hz peak.
  pcm="$OUT/media/${base}.wav"
  if ffmpeg -y -i "$mp4" -ac 1 -ar 16000 "$pcm" >/dev/null 2>&1; then
    python3 - "$pcm" >>"$OUT/summary.md" <<'PY'
import sys, wave, math, array
path = sys.argv[1]
with wave.open(path, "rb") as w:
    n = w.getnframes(); rate = w.getframerate(); raw = w.readframes(n)
samples = array.array("h"); samples.frombytes(raw)
if not samples:
    print("rms: empty"); raise SystemExit
# Goertzel @ 660 Hz (old PageAudioSynth tone) vs broadband RMS.
target = 660.0
omega = 2 * math.pi * target / rate
coeff = 2 * math.cos(omega)
s_prev = s_prev2 = 0.0
acc = 0.0
for s in samples:
    acc += s * s
    s_prev2, s_prev = s_prev, s + coeff * s_prev - s_prev2
power660 = s_prev2 * s_prev2 + s_prev * s_prev - coeff * s_prev * s_prev2
rms = math.sqrt(acc / len(samples))
norm660 = math.sqrt(max(0.0, power660)) / max(1.0, len(samples))
print(f"rms={rms:.1f} tone660_norm={norm660:.6f}")
if norm660 > 500 and rms > 100:
    print("SYNTH_TONE_SUSPECT")
    sys.exit(3)
PY
    status=$?
    if [[ $status -eq 3 ]]; then
      SYNTH_HIT=1
    fi
  fi
done

echo "pulled → $OUT/pulled" | tee -a "$OUT/summary.md"
echo "audio_ok=$AUDIO_OK synth_hit=$SYNTH_HIT" | tee -a "$OUT/summary.md"
if [[ "$SYNTH_HIT" -ne 0 ]]; then
  echo "error: synthetic 660 Hz tone detected in MP4" >&2
  exit 1
fi
echo "Store docs: $STORE/docs/emulator-debug-setup.md" | tee -a "$OUT/summary.md"
