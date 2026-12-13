# Zetteldraw

Handwriting-first notes on Boox. Proven on a **Go 7 Color II**: a third-party app can match Notes-like stylus latency via the **Onyx Pen SDK `TouchHelper` raw/scribble path** (live ink by the e-ink controller, not Android `View` drawing).

Tip APK: [https://zetteldraw.com/apk](https://zetteldraw.com/apk). **Product behavior (UI + sync, regression checklist):** [docs/product-behavior.md](docs/product-behavior.md). Full correctness argument: [docs/CORRECTNESS.md](docs/CORRECTNESS.md).

---

## The only three irreversible bugs

UI bugs are recoverable. These three are not — they permanently lose or corrupt notes. Everything we ship for data safety is aimed at them.

| # | Irreversible bug | Why it matters |
| --- | --- | --- |
| **1** | **Corrupted data** | Wrong-page strokes, torn logs, half-applied merges: the ink the user drew is gone or lies. |
| **2** | **Lost data from pages** | Move / reorder / tear that drops a page or files it into the wrong notebook so it looks gone. |
| **3** | **Lost data from bad sync / restore** | Empty seeds clobbering cloud, two writers racing, Play cutover without a complete backup. |

### Core guarantees (enforced)

**Single device, Confirm enabled (Move / ink):**

- Strokes bind to the viewport at pen-down (`InkViewport` + navigation fence). Scroll/tab cannot rebind them.
- One write-behind writer: UI never waits on encode/`fsync`; pull skips unflushed edits; push sends only ink on disk.
- Move resolves by **page id**; cross-notebook **dest disk before source tear**; `holdFlush` blocks queued `saveInk` and sync **pull** mid-tear (v46 / v61 / v62).
- Move destination is the **open collection**, not the midline page’s sheet; Confirm disabled while lists load; stale parent midline → append on dest (v63).

**Google account + sync (v64):**

- **One live writer** per account. Second Boox gets `403 not_live_writer` on push until **Prepare transfer** (live Boox) → web **Hand off** + claim.
- Hand off refused until `/web/backup-status` ready **and** Prepare transfer (or lost-device confirm).
- Never-synced device: **pull before push**; untouched seeds (`updated_at === 0`) are not queued first and cannot clobber server notebooks.
- `markSynced` only when outbox is empty. Missing S3 ink fails the pull clearly (cursor does not skip past it).

### Explicit non-guarantees

- **Multi-device concurrent edit of one notebook** without Hand off: whole-log LWW (loser → hidden conflict copy), not stroke CRDT merge.
- **Kill** after dest rewrite / before source flush (brief duplicate), or in the write-behind window (newest unflushed snapshot may be lost).
- **Web titles ≠ restore-safe.** Postgres metadata does not prove `notebook_logs` are in S3.
- Partial outbox + uninstall; missing S3 objects; Documents mirror is not auto-imported after uninstall.
- Intentional Wipe / Delete / Lasso Cut (by design). Pre-v63 wrong-dest Moves already synced.

Tests that lock the guarantees (names encode the claim):  
`InkNavigationTest.*`, `WriteBehindTest.*`, `LiveWriterInkPolicyTest.*`, `PageMoveSafetyTest.staleSliceIndexStillMovesTheRequestedPageNotItsNeighbor`, `PageMoveScratchpadToSubNotebookTest.syncPullDuringHeldCrossNotebookMoveCannotDropPage`, `…placeIntoHomePageChildIgnoresStaleParentMidlineTarget`, `EnsureUnsyncedQueuedTest.markSyncedOnlyWhenOutboxEmpty`, server `writer.test.ts` / `backup-status.test.ts` / `lww.test.ts` (`rejects untouched seed placeholders…`). Details and concurrency model: [docs/CORRECTNESS.md](docs/CORRECTNESS.md).

### Scale (honest limits — not race proofs)

Race invariants assume the process stays alive. They do **not** mean an unbounded Scratchpad fits in ~256 MB heap.

**Cold start:** shell first, then `openScratchpad` — the same select/open path as tapping Scratchpad (default selection). Dense Ready first paint runs on `UiExecutors.renderer` (`ReadyFirstPaintTest`). Ensure is single-flight; structure chrome can paint before full stroke replay.

| Envelope | Expectation on tip **v69+** |
| --- | --- |
| **~100 pages** / light–moderate ink (log ≲ few MB) | **Safe** for open, draw, lasso, Move, sync/Prepare |
| **~1 000 pages** or fat log (~10–20 MB; prod Scratchpad ~14 MB) | UI **degrades** (O(n) open/lasso/erase). **Prepare/push heap OK** — v69 streams blobs >256 KiB via `PUT /sync/blob` (fixes ≤v68 ~75 MB Base64 OOM). Drain time still ∝ whole-log upload. |
| **~10 000 pages** / huge log | **Fail risk** — open/replay, flush re-read, and pull `byte[]` can still OOM; not a watertight “sync always works” claim |

Remaining gap: streaming **decode/open/pull-apply**, not the Prepare Base64 path. Full table: [docs/CORRECTNESS.md § Scale](docs/CORRECTNESS.md#scale-pages--strokes--heap--not-a-race-proof).

---

## What it does

Top to bottom:

1. **Compact top bar** (one chrome strip): `[Scratchpad sheet icon] | active notebook | + | hint | Undo · Redo | Pen · Eraser · Lasso | Settings`. No persistent list of top-level notebooks and no child-notebook bars — more room for the page. Scratchpad stays pinned left. The active chip shows the open notebook title (on Scratchpad, the most recent notebook, not underlined); on Scratchpad one tap selects it, otherwise a tap opens the **same wide multi-column hierarchy menu** used by Move / Place under, then pick any notebook. **+** creates under the open notebook (top-level on Scratchpad). Hold the active chip to rename, place under, make top-level, or delete that notebook. The Scratchpad icon has no hold menu. Read the launch timeline from **Settings → Launch log** (same text as `files/launch-log.txt`). **Settings → Stream diagnostics automatically (Wi-Fi only)** is a remembered checkbox (default off), with a live status line under it. When ticked, the Launch log plus crash/restore breadcrumbs stream over unmetered Wi‑Fi to `POST /sync/diag` (see [docs/sync-diag.md](docs/sync-diag.md)).
   - Undo / Redo / tools / Settings share this same bar (Lucide icons, black on white). The active tool has a 2 dp black underline; Undo / Redo fade when empty. Tool chrome, `PageInkView` tool enum, and the TouchHelper brush share one `ToolController.setTool` path so the underline cannot stick on Pen while the stylus draws a lasso dash. After a lasso move the tool stays **Lasso** (Notes). Link / Reorder keep the bottom Confirm/Cancel snackbar — not folded into the top bar.
   - Style: controls are borderless (icons, +, Move, the page ⋯, menu rows), with tap targets of at least 48 dp. A menu or form is one thin frame with plain rows inside, never a box inside a box.
   - A stroke is points on the notebook's paper. It has an id and no page. Pages are slices of that paper. The dashed line is a mark at a slice edge, not a gap, and it does not cut a stroke. Pen-up appends one stroke however many slices it crosses. The lasso hit-tests in paper coordinates, including across the mark, and a drag adds one (dx, dy). Undo subtracts it. The eraser deletes whole strokes by id. The only cut is tear: Delete, Wipe, and Move.
   - Undo / redo covers pen strokes, eraser passes and lasso moves. On the paper, undo appends the inverse record (delete the stroke, append it again, or subtract the drag). The stack holds 50 steps for the open notebook and is cleared when another list opens, a pull replaces the log, or the app restarts.
   - **Wipe** and **Delete page** apply immediately (no confirm) and offer one ~5s Undo snackbar on the same chip. Wipe clears the page's ink and keeps the slice. Sync waits until the undo window ends. Neither tear is stroke-history undo.
2. Drawing area: a continuous vertical scroll of pages separated by a dashed line. Finger scrolls; the stylus draws.
   - The Scratchpad and every notebook are the same kind of page list: pages in order, Ready slices only (append via **Create new page**). A parent does not show its children's pages. An empty notebook shows the Create new page control. The **first** open of a collection jumps to its last page (or the empty sheet). After that, leaving and coming back restores the scroll left behind (in-memory for the session, and in SharedPreferences across process death). An explicit scroll (a page link) still wins for that navigation.
   - A page is as tall as the drawing area under the compact top bar (minus the gap), so one whole page and its controls fit on screen. On the Go 7 Color II (1264×1680, xhdpi, full screen) that is roughly **1264×1480** with the single chrome strip. Pages from before v10 whose ink reaches below that keep their old full-window height (1264×1680 there), so no ink is cropped or shifted.
3. Top left of every page: its number as **k/n** (n is the Ready slice count), small and grey, with no ink under it. Bottom left: link refs, then **Link** and **Reorder** (word-sized). Bottom right: **Move** and **⋮**. **Link** and **Reorder** share the navigate-to-target family: each opens a floating bottom snackbar; navigate with normal chrome/scroll; Confirm enables on a valid target. Link stores two page ids. Reorder places the source **before** the page under the viewport midline (`Place … before …` / `Place … in …` when midline is past the last page) — same-notebook or cross-notebook; dense pages stay atomic; undo is not offered for page place. Snackbar page refs are current-only (no `/total`); top-left chrome stays `k/n`. **Move** opens a **wide multi-column notebook hierarchy menu** (not snackbar+nav) so Scratchpad pages can be filed without visiting the dest; pick a notebook (or **+ New notebook**) and the page appends as newest (page id + holdFlush / dest-id safety kept). **Place under…** on the active notebook chip uses that same shared hierarchy menu to pick a parent (self/descendants omitted). In any of these menus, **hold a notebook row and drag** it: release on the upper half of a row to place it before that row, on the lower half to nest it inside as the last child, or on empty panel space to make it top-level last — one row write on release, so a cancelled or invalid drop changes nothing. **⋮** opens Wipe / Delete page (immediate tear + Undo snackbar). Every Ready slice (blank or inked) supports Link / Reorder / Move / ⋮; append via Create new page. No built-in Trash.

**Lasso** (select and move ink on the notebook paper):

- Tap **Lasso**, then circle ink. The firmware draws the outline dashed, with no lag. A stroke is selected when at least half its points are inside; a dot when its point is inside. Hit-testing thins the outline for speed and only rebuilds the page slices that are on screen, so a dense page does not freeze after lift.
- The selection gets a dashed box, and raw drawing pauses. Drag the box with the pen or a finger. During the drag only a moved bitmap is repainted, in fast monochrome mode (the page bases from select are reused; the dense page is not re-rendered each frame). On one-sheet notebooks the box can cross the dashed mark; the drag is one shift. Holding near the top or bottom of the drawing area edge-scrolls the sheet so ink can be carried onto other pages without fighting Onyx raw drawing (pen stays paused for the selection).
- A compact floating pill above the dashed selection offers **Cut · Copy · Delete** (optional **Paste** if the clipboard is already full). It anchors once to the settled selection box (not while the firmware circle is still clearing). After Copy or Cut, scroll notebooks normally, then **long-press** on a page for **Paste** (at the hold point) or **Clear clipboard**. No edge-scroll while dragging a selection — transport is Copy/Paste.
- On release the strokes move first, then one refresh shows them at the destination (no flash back to the origin). Only slices that met the move are invalidated. The notebook log appends one translate record, the tool stays on **Lasso**, and raw drawing resumes after 500 ms.
- Tap outside the box to cancel. **Undo** puts a lasso move back; **Redo** moves it again.

Live ink uses `TouchHelper.create` → `openRawDrawing` → `setRawDrawingEnabled(true)` on one `SurfaceView` under the page stack, with hardware render on. Live stroke style is **`TouchHelper.STROKE_STYLE_FOUNTAIN`**, base width **0.50mm** (Notes default) via `TypedValue.COMPLEX_UNIT_MM`, **black only** (pen color menu / Kaleido Color CU path removed). TouchHelper has no public setter for Notes pressure 30% or stroke stabilization 60%, so those stay firmware-default. Paper pen-up paints the new stroke into cached slice bitmaps instead of rebuilding the whole sheet.

Completed strokes freeze to a per-page bitmap on pen-up. Eraser deletes whole strokes. Raw drawing pauses while scrolling or while a menu or form is open. Menus and forms are drawn inside the window because separate popup windows do not show over the TouchHelper surface on Boox.

## Storage and sync

Local-first. Day to day the live Boox is the source of truth; cloud is backup + restore seed. See [docs/CORRECTNESS.md](docs/CORRECTNESS.md) for the irreversible-bug argument.

- **SQLite (Room)** holds the library on device. A pen-up appends one stroke to the notebook's in-memory log and returns. One writer thread appends only that tail to `files/ink/<notebook-id>.zdl` and then updates the log row. It does not rewrite the notebook on every pen-up. The UI thread never waits on ink writes, sync or the network.
- **Strokes and navigation**: the Onyx SDK posts pen callbacks to the main thread, so each stroke is converted with the page layout and scroll that were on screen when it was drawn (`InkViewport`), and scrolls or page-list changes apply only after strokes already queued. Debug builds log main-thread I/O (StrictMode) and stalls (`adb logcat -s zd-stall zd-repo`).
- **Ink files**: the notebook log is `files/ink/<notebook-id>.zdl` (magic `ZDL`); its layout is `data/NotebookPaper`. The only ink SoT is this Ready log — there are no per-page `.zdi` files and no BoardStore JSON.
- Tables `notebooks`, `boards`, `notebook_logs`, and `page_links` match Postgres column for column (`server/migrations/`). A page link is the two page ids. It syncs as its own row and copies no ink. **Delete page** tear-deletes the page (links tombstone when the undo window commits). A unit test fails if columns drift. `notebook_logs` is one append-only ink log per notebook. Two devices editing one notebook without Hand off are editing that one object under whole-log LWW: the loser is shelved as a hidden conflict copy (ink not silently deleted; not a merged CRDT). A pull replaces the log and cannot leave half a stroke. `boards` rows are identity only (no ink). Device-only tables: `outbox` (rows still to push) and `sync_state` (the pull cursor).
- **Google accounts (v64):** one **live writer** per account. `POST /sync/push` is gated by `assertCanPush`; cutover uses web Settings → **Hand off** → new device `POST /sync/claim-writer`. Never-synced devices **pull before push**; untouched seeds are not uploaded until after restore.
- Ids are client UUIDs. Order uses fractional `position` keys (`a0`, `a0V`, …), so appending as newest or moving a page touches one row.
- Deletes are tombstones (`deleted_at`). Conflicts are last-write-wins per row. A losing log with different ink is kept as a hidden conflict copy (`conflict_of`), so ink is never dropped.
- **Backup without a server**: ink files plus `index.json` are mirrored to `Documents/zetteldraw/`, which survives an uninstall (not auto-imported after reinstall).

**Sync is off until a server URL is set.** Build with one:

```bash
./gradlew :app:assembleDebug -Pzetteldraw.syncUrl=http://<mac-lan-ip>:8787 -Pzetteldraw.syncToken=dev-device-token
```

With a URL set, WorkManager syncs every 15 minutes when the network is up, and again each time the app goes to the background. Failures retry with backoff. `SyncConfig.save()` can set the URL at runtime for a future settings screen.

## Sync server (`server/`)

TypeScript on Node 22 (Fastify, `pg`, BlobStore→R2 Worker). Metadata goes in Postgres; ink blobs are content-addressed at `ink/<sha256>` on R2 (in-memory locally via `BLOB_STORE=memory`). Auth is Google (or a legacy device token until claim). Push for Google users requires the live-writer lease. See [server/README.md](server/README.md) for the protocol.

```bash
cd server
docker compose up -d --build --wait     # Postgres + sync (memory blobs) on :8787
curl localhost:8787/healthz
```

Tests:

```bash
cd server && npm ci && npm test                   # unit: LWW, validation, migrations
WITH_ANDROID=1 npm run test:integration           # compose up, push/pull round trip, Android client end-to-end, compose down
cd .. && ./gradlew :app:testDebugUnitTest         # Android: Ready log, Move/delete safety, sync policy, UI flows, schema contract
```

Tested target: Boox Go 7 Color II (Android 13, Kaleido 3, optional InkSense stylus).

## Web overview (`web/`)

A read-only companion for a big monitor: notebooks sidebar, text page list (column slider / `−` / `=`), full-size viewer that **replays Ready `.zdl` strokes on a canvas** (click a page; arrows flip, Esc closes). **No drawing and no library edits from the browser** — rename/move/reorder are refused. The intentional web writes are the lease ceremony: Settings → **Move to a new device** → **Hand off** / Cancel / lost-device confirm (Hand off blocked until the live Boox **Prepare transfer** or lost-device ack, and backup-status is ready). Notebook titles alone are not a hydrate proof; use the backup banner before Play cutover.

Next.js 16 + TypeScript + Tailwind + shadcn/ui. Sign in with Google (or a local device token for demos). The token is kept in an httpOnly cookie, and the Next server proxies `/api/zd/*` to the sync server's `/web/*`, so the browser never talks to the sync server directly.

Run everything with Docker and load the demo library, which is fake notebooks and pages so you do not need a Boox:

```bash
cd server
docker compose up -d --build --wait                        # Postgres + sync (memory) :8787 + web :43917
docker compose run --rm sync node dist/scripts/seed.js     # optional: demo notebooks and pages
open http://localhost:43917                                # device token: dev-device-token
```

Set `ZD_DEVICE_TOKEN` on the web service to drop sign-in entirely: the Next server uses that token for every call, and anyone who can open the site sees and can reorder the library. The hosted site at zetteldraw.com runs this way. Locally: `ZD_DEVICE_TOKEN=dev-device-token docker compose up -d`.

Dev mode, against a running sync server:

```bash
cd web && npm ci
ZD_SERVER_URL=http://127.0.0.1:8787 npm run dev            # http://localhost:43917
npm test && npm run lint && npm run typecheck
```

Production web deploy is `scripts/deploy-web.sh`. It builds, deploys `zetteldraw-web`, runs `scripts/smoke/web.mjs` against the throwaway library, and rolls the previous Worker version back if smoke fails. The smoke account must already hold the notebook shape in `scripts/smoke/notebook-shape.json`. Set `SESSION_SECRET` and `DATABASE_URL`, or `ZD_SESSION_SECRET_FILE` and `ZD_DATABASE_URL_FILE`. After a Fly deploy, run `scripts/smoke-after-fly.sh`. If smoke fails and `flyctl` plus `FLY_ROLLBACK_IMAGE` are set, that script redeploys the previous image. Fly itself is not deployed from this script.

**Ink preview.** There is no separate thumbnail / ZDI picture pipeline. The companion fetches the Ready notebook log (`GET /web/notebooks/:id/ink`) and the browser replays strokes onto a canvas (same APPEND/DELETE/TRANSLATE/TEAR/EXTEND rules as `NotebookPaper`). Lists are text-only; opening a page shows real Ready ink, not a blank placeholder or a parallel `.zdi` PNG SoT. See [docs/web-ready-stroke-preview.md](docs/web-ready-stroke-preview.md).

Web endpoints (bearer device token, no schema header):

| Endpoint | |
| --- | --- |
| `GET /web/notebooks` | Scratchpad first (`id: "scratchpad"`), then notebooks by `position`, with page counts |
| `GET /web/notebooks/:id/pages` | Live Ready pages in order; includes `ink_url` for the notebook log |
| `GET /web/notebooks/:id/ink` | Ready `.zdl` bytes (client canvas replay) |
| `GET /web/backup-status` | Ready only when every owned board + `notebook_log` ink blob exists in S3 |
| `GET /web/writer`, `POST /web/writer/hand-off`, `POST /web/writer/lost-device`, `POST /web/writer/cancel` | Live-writer status and Hand off ceremony (Hand off requires Prepare transfer or lost-device ack + backup ready) |
| `POST /sync/prepare-transfer` | Live Boox final-sync ack; unlocks web Hand off |

## Build

Requires JDK 17+, Android SDK platform 35, and network access to Onyx's Maven repo (HTTP):

`http://repo.boox.com/repository/maven-public/`

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
```

Play App Bundle (unsigned unless `keystore.properties` or `ZETTELDRAW_STORE_*` is set; release builds do not embed `zetteldraw.syncToken`). Sync URL and the public Google Web client id are baked by default; override with `-P` only for LAN/dev:

```bash
./gradlew :app:bundleRelease
```

The hosted sync URL is the one in `render.yaml`. Signing, the upload keystore, and the Play Console checklist are in [docs/play-store/README.md](docs/play-store/README.md).

APK:

`app/build/outputs/apk/debug/app-debug.apk`

`applicationId` is `com.zetteldraw.penpoc`, the same id as existing sideloads. A Play build is signed with the upload key, then by Play App Signing, not with `app/debug.keystore`, so it will not install over a debug-signed sideload until that install is removed.

Debug builds are signed with the committed `app/debug.keystore` (standard `android` / `androiddebugkey` debug credentials), so a build from any machine installs over any other without uninstalling.

The Boox Maven host is HTTP-only. Gradle is already allowed to use that insecure repo. Do not switch it to HTTPS; the server does not serve the artifacts that way.

SDK coordinates (already in `app/build.gradle.kts`):

- `com.onyx.android.sdk:onyxsdk-pen:1.5.5`
- `com.onyx.android.sdk:onyxsdk-device:1.3.6`

`onyxsdk-pen` ships `libonyx_pen_touch_reader.so` for `arm64-v8a` (the Go 7 Color II ABI). No extra device `.so` files need to be copied into this repo.

## Install on a Go 7 Color II

1. On the device: **Settings → More settings → Developer options → USB debugging**.
2. Connect USB (or `adb connect <ip>:5555` after wireless debugging).
3. Install:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Sideload without adb: copy the APK to internal storage and open it in **Storage**. Allow install from that source if prompted.

4. Open **Zetteldraw**. You land on the last Scratchpad page (or an empty sheet with **Create new page**). Draw with the stylus; finger-scroll through pages. **Move** opens the notebook hierarchy menu and appends the page there; **Reorder** opens a bottom snackbar and Confirm places the page before the midline target in the **open** collection. A dense page Moves in one step: either both notebooks update, or neither does — ink is not dropped mid-move. **Eraser** deletes strokes; a page's **⋮** wipes or deletes it.

If the screen stays white and nothing appears under the pen:

- Confirm this is a stylus-capable Go 7 Color II firmware, not a finger-only Go Color 7 Gen 1.
- Check `adb logcat | grep -i -e TouchHelper -e onyx -e zetteldraw -e penpoc`.
- Hidden API exemption is already applied in `PenApp`. Do not remove it; TouchHelper needs it on Android 13.

## Remaining device step

None for a normal Gradle build: the Pen SDK is pulled from `repo.boox.com` at compile time.

If that Maven host is blocked, download the AAR yourself and drop it in `app/libs/`:

`http://repo.boox.com/repository/maven-public/com/onyx/android/sdk/onyxsdk-pen/1.5.5/onyxsdk-pen-1.5.5.aar`

Then point `implementation` at `files("libs/onyxsdk-pen-1.5.5.aar")` plus the transitive `onyxsdk-device` / `onyxsdk-base` artifacts from the same repo. The Java wiring in `CanvasActivity` does not change.

## Layout

- `PenApp` — Hidden API bypass required by Onyx on Android 11+.
- `CanvasActivity` — the compact top bar (Scratchpad, active-notebook switcher, +, undo/redo, tools, Settings), page slots with page number, link lines, Link, Move and ⋯ (Wipe / Delete).
- `PageScroller` — finger scroll over the page stack; forwards stylus gestures to the ink surface, and every touch while a lasso selection is up.
- `PageInkView` — `SurfaceView` + `TouchHelper` live ink; paints the visible pages at the current scroll offset. Owns raw-drawing pause/resume, and the lasso selection, drag preview and commit.
- `Lasso` — lasso hit-test, offset clamping, move (rewrites points, keeps ids).
- `InkHistory` — undo / redo stack of stroke edits by id (add, remove, move), capped at 50.
- `InkRenderer` — pressure + end-taper freeze strokes and eraser hit-tests.
- `data/BoardRepository` — what the UI calls: one `pages(notebookId)` list for the Scratchpad (`null`) and each notebook (Ready slices only); save ink, move, wipe, delete pages, and create / rename / delete notebooks. `RoomBoardRepository` implements it with Room, the `.zdl` ink log (`InkSheetStore` / `NotebookPaper`) and the Documents mirror.
- `sync/` — `SyncEngine` (on a never-synced device: pull, claim live writer, then push; otherwise claim → push → pull), `SyncClient` (HTTP, including `/sync/claim-writer`), `SyncWorker` / `SyncScheduler` (WorkManager), `SyncConfig`.
- `server/` — sync service, shared SQL migrations, live-writer lease, web endpoints (Ready ink bytes), docker-compose.
- `web/` — Next.js read-only overview + Hand off Settings ceremony.
- `docs/CORRECTNESS.md` — invariants, concurrency model, tests, non-guarantees, and **Scale** (heap / sync payload / OOM envelope) for the three irreversible bugs.
- `docs/compact-backup.md` — Settings → Compact & back-up to cloud: the sidecar / fixed-point / swap gate and the PUT-only R2 drop box (`workers/backup-dropbox`).
