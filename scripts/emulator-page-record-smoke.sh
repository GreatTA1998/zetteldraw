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

# Inject a 440 Hz AAC so remux is verifiable even when the AVD was started
# with -no-audio (MediaRecorder.start fails). Not the old 660 Hz synth path.
INJECT="$OUT/inject-narration.m4a"
ffmpeg -y -f lavfi -i "sine=frequency=440:duration=1.2" -c:a aac -b:a 64k -ac 1 -ar 16000 \
  "$INJECT" >/dev/null 2>&1
"$ADB" shell "run-as $PKG mkdir -p /data/data/$PKG/files/page-record"
"$ADB" shell "run-as $PKG sh -c 'cat > /data/data/$PKG/files/page-record/inject-narration.m4a'" <"$INJECT"
"$ADB" shell "run-as $PKG ls -la /data/data/$PKG/files/page-record/inject-narration.m4a"

"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/.CanvasActivity" --ez zd_page_record_smoke true
# Encode is slow under TCG; wait until ≥2 MP4s or timeout.
for i in $(seq 1 40); do
  n=$("$ADB" shell "run-as $PKG sh -c 'find /data/data/$PKG/files/page-record -name \"*.mp4\" 2>/dev/null | wc -l'" | tr -d '\r')
  echo "waiting encode i=$i mp4s=${n:-0}"
  if [[ "${n:-0}" -ge 2 ]]; then
    break
  fi
  sleep 15
done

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

def goertzel(samples, rate, target):
    omega = 2 * math.pi * target / rate
    coeff = 2 * math.cos(omega)
    s_prev = s_prev2 = 0.0
    for s in samples:
        s_prev2, s_prev = s_prev, s + coeff * s_prev - s_prev2
    power = s_prev2 * s_prev2 + s_prev * s_prev - coeff * s_prev * s_prev2
    return math.sqrt(max(0.0, power)) / max(1.0, len(samples))

acc = sum(s * s for s in samples)
rms = math.sqrt(acc / len(samples))
n660 = goertzel(samples, rate, 660.0)
n440 = goertzel(samples, rate, 440.0)
print(f"rms={rms:.1f} tone660_norm={n660:.6f} tone440_norm={n440:.6f}")
if n660 > 500 and rms > 100 and n660 > n440 * 2:
    print("SYNTH_TONE_SUSPECT")
    sys.exit(3)
if n440 > 50 and rms > 20:
    print("INJECT_440_OK")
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
if [[ "$AUDIO_OK" -eq 0 ]]; then
  echo "error: expected at least one MP4 with an audio track (inject/mic)" >&2
  exit 1
fi
echo "Store docs: $STORE/docs/emulator-debug-setup.md" | tee -a "$OUT/summary.md"
