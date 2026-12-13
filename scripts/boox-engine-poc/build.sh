#!/usr/bin/env bash
# Compile unchanged Boox replay classes against PoC stubs. Does not edit app/.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
poc="$root/scripts/boox-engine-poc"
out="$poc/build"
rm -rf "$out"
mkdir -p "$out/classes"
javac --release 17 -d "$out/classes" \
  "$poc/stubs/com/onyx/android/sdk/data/note/TouchPoint.java" \
  "$poc/stubs/com/onyx/android/sdk/api/device/epd/EpdController.java" \
  "$poc/stubs/android/graphics/RectF.java" \
  "$poc/stubs/android/graphics/Color.java" \
  "$poc/stubs/android/graphics/Canvas.java" \
  "$poc/stubs/android/graphics/Paint.java" \
  "$poc/stubs/android/graphics/Bitmap.java" \
  "$root/app/src/main/java/com/zetteldraw/penpoc/data/InkFileStore.java" \
  "$root/app/src/main/java/com/zetteldraw/penpoc/InkRenderer.java" \
  "$root/app/src/main/java/com/zetteldraw/penpoc/data/NotebookPaper.java" \
  "$poc/src/PageDigest.java" \
  "$poc/src/PagePaint.java" \
  "$poc/src/HeapProbe.java" \
  "$poc/src/OpenHarness.java" \
  "$poc/src/PageSheet.java" \
  "$poc/src/SliceDraw.java"
( cd "$out/classes" && jar cf "$out/engine.jar" . )
echo "jar_bytes=$(wc -c < "$out/engine.jar")"
