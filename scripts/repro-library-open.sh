#!/usr/bin/env bash
# Reproduce a notebook-open crash from a real library — no Boox logcat needed.
#
#   scripts/repro-library-open.sh --fetch <deviceId>/<yyyymmddThhmmssZ> <library-dir>
#   scripts/repro-library-open.sh <library-dir> [notebook title]
#
# --fetch downloads one Compact & back-up run (<sheetId>.zdl + manifest.json)
# from the private R2 bucket (needs CLOUDFLARE_API_TOKEN with R2 read and
# CLOUDFLARE_ACCOUNT_ID). Keep the library on the machine you debug on — never
# commit it or put it in a store.
#
# The run drives LibraryOpenHarnessTest through the real CanvasActivity,
# repository and heal code on those files: cold start opens the Scratchpad,
# then every notebook (or only the titled one) is picked from the chip menu.
# It fails when anything throws — an OutOfMemoryError kills the test JVM the
# way it kills the app — when a log is newly quarantined, or when any
# notebook's ink changes on disk other than by taking back a parked log.
# Parked logs (<sheetId>.zdl.corrupt.<ms>, as v234–v239 left them on the
# device) go in <library-dir> beside the live ones.
#
# Backups carry no page links; put "sourcePageId>targetPageId" lines in
# <library-dir>/links.txt (from the device's page_links or the sync server's).
# Each open prints how many ink logs it replayed; it should be the Scratchpad
# and the opened notebook, not the library. ZD_TEST_HEAP (default 384m; the
# JVM needs about twice ART's 192m) bounds the heap: v239 replayed all 54 logs
# opening a notebook that links a deleted page and died at 384m; v240 replays 2.
# Every notebook opened in one JVM stays Ready, so a whole-library run needs
# ZD_TEST_HEAP=2g.
# Robolectric draws nothing, so a crash inside Skia / Onyx still needs a device.
set -euo pipefail

if [[ "${1:-}" == "--fetch" ]]; then
  run="${2:?--fetch <deviceId>/<utc run>}"; out="${3:?--fetch needs an output dir}"
  : "${CLOUDFLARE_API_TOKEN:?}" "${CLOUDFLARE_ACCOUNT_ID:?}"
  api="https://api.cloudflare.com/client/v4/accounts/$CLOUDFLARE_ACCOUNT_ID/r2/buckets/zetteldraw-backup/objects"
  mkdir -p "$out" && chmod 700 "$out"
  curl -fsS -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" "$api?prefix=$run/&per_page=1000" |
    python3 -c 'import json,sys,urllib.parse as u; [print(o["key"], u.quote(o["key"], safe="")) for o in json.load(sys.stdin)["result"]]' |
    while read -r key quoted; do
      name="${key##*/}"; [[ "$name" == *.zdl ]] && name="${name:0:36}.zdl"
      curl -fsS -H "Authorization: Bearer $CLOUDFLARE_API_TOKEN" "$api/$quoted" -o "$out/$name"
    done
  echo "fetched $(ls "$out" | wc -l) files into $out"
  exit 0
fi

lib="$(cd "${1:?library dir}" && pwd)"
links=""
[[ -f "$lib/links.txt" ]] && links="$(paste -sd, "$lib/links.txt")"
cd "$(dirname "$0")/.."
# A JVM killed by OOM leaves Robolectric's copy of the library behind.
trap 'rm -rf "${TMPDIR:-/tmp}"/robolectric-LibraryOpenHarnessTest_*' EXIT
ZD_LIBRARY="$lib" ZD_OPEN="${2:-}" ZD_LINKS="$links" ZD_TEST_HEAP="${ZD_TEST_HEAP:-384m}" \
  ./gradlew :app:testDebugUnitTest --rerun --tests com.zetteldraw.penpoc.LibraryOpenHarnessTest -i --console=plain |
  grep -E "zd-harness|OutOfMemoryError|THREW|quarantined|ink changed|BUILD"
