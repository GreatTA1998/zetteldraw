# Notebook benchmark: main, this branch, tldraw, Excalidraw

A record of one past run, not of the current code: "main" is `ed7a253` and "this branch" is the web-engine branch as it was then.

One notebook, four apps, the same machine and browser. The notebook is a
full-size copy of Elton's largest log (32,413,027 bytes, sha256 `5862b560…`;
72 pages, 16,892 strokes, 940,586 points). Its strokes are his data, so
neither the log nor `canvas/public/strokes.json` is committed.

## Results

Chrome 157, headed on Xvfb (60 Hz, software rendering, no GPU), 4 vCPU VM,
1280×800 viewport. Each number is the median of 3 runs, each in a fresh
browser profile.

| App | Cold open | Reload | Retained heap (page + worker) | Pan p50 / p95 / worst frame | Frames over 20 ms |
| --- | --- | --- | --- | --- | --- |
| main (`origin/main`, ed7a253) | 2.61 s | 1.01 s | 151.3 MB (17.2 + 134.1) | 16.7 / 33.4 / 166.7 ms | 5% |
| this branch | 2.95 s | 1.22 s | **67.8 MB** (17.4 + 50.3) | **16.7 / 16.7 / 16.8 ms** | **0%** |
| tldraw 5.7.0 | 4.79 s | 3.62 s | 392.5 MB | 116.6 / 133.4 / 216.7 ms | 100% |
| Excalidraw 0.18.1 | 3.27 s | 3.26 s | 149.4 MB | 16.8 / 100.1 / 150.0 ms | 49% |

Raw rows: `node bench/run.mjs` prints one JSON line per run.

## What is measured

- **Cold open**: a fresh profile (empty OPFS, HTTP cache and storage) loads
  the app. The time runs from navigation start until the first 16 pages
  (two rows) show ink, plus two animation frames. For main and the branch,
  this includes downloading the 32 MB log from the local sync Worker,
  replaying it in Boox's engine and painting. For tldraw and Excalidraw,
  it includes fetching and parsing the 18 MB `strokes.json` and creating
  the shapes.
- **Reload**: the same, after `page.reload()` in that profile.
- **Retained heap**: 3 s after the cold open, forced GC twice in every page
  and worker target (`HeapProfiler.collectGarbage`), then the sum of
  `Runtime.getHeapUsage` `usedSize + backingStorageSize`. That counts JS
  and wasm-GC objects plus ArrayBuffers (the engine's point arrays). It
  excludes canvas bitmaps and GPU memory. main keeps every thumbnail it has
  painted, at 480×638 (1.2 MB each, 88 MB once all 72 have been on screen).
  The branch keeps a canvas only for cards near the viewport, at their
  on-screen size (about 150×200).
- **Pan**: scroll the notebook overview top to bottom and back, 20 px per
  animation frame, recording `requestAnimationFrame` intervals. main and
  the branch scroll their page grid (8 columns). tldraw and Excalidraw show
  the same strokes in the same layout (8 page-size frames per row, 150 px
  wide on screen) and move their camera by 20 screen px per frame. Their
  total scroll is shorter (74 frames against 114) because there is no card
  chrome between pages.

The strokes reach tldraw and Excalidraw exactly as the branch's Boox engine
decodes them (`export-strokes.mjs`): tldraw `draw` shapes (`isPen`, pressure
from the per-point width) and Excalidraw `freedraw` elements (per-point
pressures, `simulatePressure: false`). tldraw refuses more than 4,000 shapes
per page by default, so `maxShapesPerPage` is raised to 100,000. Excalidraw
runs in view mode.

## Run it

Needs Postgres 17 on 127.0.0.1:5433 (user `zd`), JDK 17 and Maven,
Chrome, and Playwright (`PLAYWRIGHT_MODULE` can point at `playwright-core`).

1. Create an empty benchmark database with the schema
   (`pg_dump --schema-only` of a migrated database into `zd_bench`). Then
   seed it:
   `ZD_DB=postgresql://zd:zd@127.0.0.1:5433/zd_bench BENCH_LOG=copy.zdl SESSION_SECRET_FILE=secret node bench/seed.mjs > token`.
   Put the log in each sync Worker's local R2:
   `npx wrangler r2 object put zetteldraw-ink/ink/<sha256> --file copy.zdl --local --persist-to <state>`.
2. For this branch and for a worktree of `origin/main`:
   - run `workers/sync` with `wrangler dev` against `zd_bench`, with `SESSION_SECRET`
     set (branch on 48797, main on 48788);
   - `npm run build` in `web`, then `ZD_SERVER_URL=http://127.0.0.1:<sync port> npx next start -p <port>`
     (branch on 43927, main on 43928);
   - front each with `node bench/door.mjs 43937 48797 43927` and `node bench/door.mjs 43938 48788 43928`.
     main's web needs `shadcn` installed (`npm i --no-save shadcn`); its
     `package.json` does not list it.
3. Export the strokes and serve tldraw/Excalidraw:
   `BENCH_TOKEN_FILE=token node bench/export-strokes.mjs`, then in
   `bench/canvas`: `npm ci && npx vite build && npx vite preview --port 43939`.
   The export reads `window.zd` from a local page,
   `web/src/app/engine-smoke/page.tsx`, that runs
   `window.zd = engine; engine.startEngine()` with `import * as engine from "@/engine"`.
   It is not committed.
4. `DISPLAY=:1 BENCH_TOKEN_FILE=token RUNS=3 node bench/run.mjs`. `APPS=branch,tldraw` picks apps;
   `BENCH_VIDEO_DIR` records the first run of each app.
