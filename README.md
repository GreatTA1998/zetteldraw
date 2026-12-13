# Zetteldraw

Handwriting-first notes on Boox. Proven on a **Go 7 Color II**: a third-party app can match Notes-like stylus latency via the **Onyx Pen SDK `TouchHelper` raw/scribble path** (live ink by the e-ink controller, not Android `View` drawing).

Tip APK: [https://zetteldraw.com/apk](https://zetteldraw.com/apk). Product behavior (UI + sync, regression checklist): [docs/product-behavior.md](docs/product-behavior.md). Full correctness argument: [docs/CORRECTNESS.md](docs/CORRECTNESS.md).

---

## The only three irreversible bugs

UI bugs are recoverable. These three are not — they permanently lose or corrupt notes.

| # | Irreversible bug | Why it matters |
| --- | --- | --- |
| **1** | **Corrupted data** | Wrong-page strokes, torn logs, half-applied merges. |
| **2** | **Lost data from pages** | Move / reorder / tear that drops a page or files it into the wrong notebook. |
| **3** | **Lost data from bad sync / restore** | Empty seeds clobbering cloud, two writers racing, Play cutover without a complete backup. |

### Core guarantees (enforced)

**Single device, Confirm enabled (Move / ink):**

- Strokes bind to the viewport at pen-down (`InkViewport` + navigation fence). Scroll/tab cannot rebind them.
- One write-behind writer: UI never waits on encode/`fsync`; pull skips unflushed edits; push sends only ink on disk.
- Move resolves by **page id**; cross-notebook **dest disk before source tear**; `holdFlush` blocks queued `saveInk` and sync **pull** mid-tear.
- Move destination is the **open collection**, not the midline page’s sheet. Confirm disabled while lists load. Stale parent midline → append on dest.

**Google account + sync:**

- **One live writer** per account. Second Boox gets `403 not_live_writer` on push until **Prepare transfer** (live Boox) → web **Hand off** + claim.
- Hand off refused until `/web/backup-status` ready **and** Prepare transfer (or lost-device confirm).
- Never-synced device: **pull before push**. Untouched seeds (`updated_at === 0`) are not queued first and cannot clobber server notebooks.
- `markSynced` only when outbox is empty. Missing S3 ink fails the pull clearly (cursor does not skip past it).

### Explicit non-guarantees

- Multi-device concurrent edit of one notebook without Hand off: whole-log LWW (loser → hidden conflict copy), not stroke CRDT merge.
- Kill after dest rewrite / before source flush (brief duplicate), or in the write-behind window (newest unflushed snapshot may be lost).
- Web titles ≠ restore-safe. Postgres metadata does not prove `notebook_logs` are in S3.
- Partial outbox + uninstall; missing S3 objects; Documents mirror is not auto-imported after uninstall.
- Intentional Wipe / Delete / Lasso Cut (by design). Pre-v63 wrong-dest Moves already synced.

Tests that lock the guarantees: `InkNavigationTest.*`, `WriteBehindTest.*`, `LiveWriterInkPolicyTest.*`, `PageMoveSafetyTest.*`, `PageMoveScratchpadToSubNotebookTest.*`, `EnsureUnsyncedQueuedTest.markSyncedOnlyWhenOutboxEmpty`, server `writer.test.ts` / `backup-status.test.ts` / `lww.test.ts`. Details: [docs/CORRECTNESS.md](docs/CORRECTNESS.md).

### Scale (honest limits — not race proofs)

Race invariants assume the process stays alive. They do **not** mean an unbounded Scratchpad fits in ~256 MB heap.

Cold start: shell first, then `openScratchpad` — the same select/open path as tapping Scratchpad. Dense Ready first paint runs on `UiExecutors.renderer` (`ReadyFirstPaintTest`). Ensure is single-flight.

| Envelope | Expectation |
| --- | --- |
| **~100 pages** / light–moderate ink | **Safe** for open, draw, lasso, Move, sync/Prepare |
| **~1 000 pages** or fat log (~10–20 MB) | UI **degrades** (O(n) open/lasso/erase). Prepare/push heap OK (blobs >256 KiB stream via `/sync/blob`). |
| **~10 000 pages** / huge log | **Fail risk** — open/replay, flush re-read, and pull `byte[]` can still OOM |

Remaining gap: streaming **decode/open/pull-apply**. Full table: [docs/CORRECTNESS.md § Scale](docs/CORRECTNESS.md#scale-pages--strokes--heap--not-a-race-proof).

UI chrome, navigation, Link/Reorder/Move, and lasso: [docs/product-behavior.md](docs/product-behavior.md). Do not invent features beyond that doc.

---

## Storage and sync

Local-first. Day to day the live Boox is the source of truth; cloud is backup + restore seed.

- **SQLite (Room)** holds the library on device. A pen-up appends one stroke to the notebook's in-memory log and returns. One writer thread appends only that tail to `files/ink/<notebook-id>.zdl`. The UI thread never waits on ink writes, sync or the network.
- Strokes convert with the page layout and scroll that were on screen when drawn (`InkViewport`). Debug builds log main-thread I/O (StrictMode) and stalls (`adb logcat -s zd-stall zd-repo`).
- The only ink SoT is the Ready `.zdl` log. No per-page `.zdi` files and no BoardStore JSON.
- Tables `notebooks`, `boards`, `notebook_logs`, and `page_links` match Postgres column for column (`server/migrations/`). `notebook_logs` is one append-only ink log per notebook. Two devices editing one notebook without Hand off use whole-log LWW; the loser is a hidden conflict copy. A pull replaces the log and cannot leave half a stroke. `boards` rows are identity only. Device-only tables: `outbox` and `sync_state`.
- One **live writer** per Google account. `POST /sync/push` is gated by `assertCanPush`. Cutover: web Settings → **Hand off** → new device `POST /sync/claim-writer`. Never-synced devices **pull before push**.
- Ids are client UUIDs. Order uses fractional `position` keys. Deletes are tombstones (`deleted_at`). A losing log with different ink is kept as `conflict_of`.
- Backup without a server: ink files plus `index.json` mirrored to `Documents/zetteldraw/` (survives uninstall; not auto-imported).

**Sync is off until a server URL is set.**

```bash
./gradlew :app:assembleDebug -Pzetteldraw.syncUrl=http://<mac-lan-ip>:8787 -Pzetteldraw.syncToken=dev-device-token
```

With a URL set, WorkManager syncs every 15 minutes when the network is up, and again when the app backgrounds. Failures retry with backoff.

## Sync server (`server/`)

TypeScript on Node 22 (Fastify, `pg`, BlobStore→R2 Worker). Metadata in Postgres; ink blobs content-addressed at `ink/<sha256>` on R2 (`BLOB_STORE=memory` locally). Auth is Google (or a legacy device token until claim). Push for Google users requires the live-writer lease. See [server/README.md](server/README.md).

```bash
cd server
docker compose up -d --build --wait     # Postgres + sync (memory blobs) on :8787
curl localhost:8787/healthz
```

```bash
cd server && npm ci && npm test
WITH_ANDROID=1 npm run test:integration
cd .. && ./gradlew :app:testDebugUnitTest
```

Tested target: Boox Go 7 Color II (Android 13, Kaleido 3, optional InkSense stylus).

## Web overview (`web/`)

Read-only companion: notebooks sidebar, text page list, full-size viewer that **replays Ready `.zdl` strokes on a canvas**. **No drawing and no library edits from the browser.** Intentional web writes: Settings → **Move to a new device** → **Hand off** / Cancel / lost-device confirm (Hand off blocked until live Boox **Prepare transfer** or lost-device ack, and backup-status is ready).

Next.js 16 + TypeScript + Tailwind + shadcn/ui. Sign in with Google (or a local device token). Token kept in an httpOnly cookie; Next proxies `/api/zd/*` to `/web/*`.

```bash
cd server
docker compose up -d --build --wait
docker compose run --rm sync node dist/scripts/seed.js
# http://localhost:43917  device token: dev-device-token
```

`ZD_DEVICE_TOKEN` on the web service drops sign-in: anyone who can open the site sees the library. Hosted zetteldraw.com runs this way. Locally: `ZD_DEVICE_TOKEN=dev-device-token docker compose up -d`.

```bash
cd web && npm ci
ZD_SERVER_URL=http://127.0.0.1:8787 npm run dev            # http://localhost:43917
npm test && npm run lint && npm run typecheck
```

**Ink preview.** No thumbnail / ZDI picture pipeline. Fetches the Ready notebook log (`GET /web/notebooks/:id/ink`) and replays strokes. See [docs/web-ready-stroke-preview.md](docs/web-ready-stroke-preview.md).

| Endpoint | |
| --- | --- |
| `GET /web/notebooks` | Scratchpad first, then notebooks by `position` |
| `GET /web/notebooks/:id/pages` | Live Ready pages; includes `ink_url` |
| `GET /web/notebooks/:id/ink` | Ready `.zdl` bytes |
| `GET /web/backup-status` | Ready only when every owned board + `notebook_log` ink blob exists in S3 |
| `GET /web/writer`, `POST /web/writer/hand-off`, `POST /web/writer/lost-device`, `POST /web/writer/cancel` | Live-writer status and Hand off ceremony |
| `POST /sync/prepare-transfer` | Live Boox final-sync ack; unlocks web Hand off |

## Build

Requires JDK 17+, Android SDK platform 35, and network access to Onyx's Maven repo (HTTP): `http://repo.boox.com/repository/maven-public/`

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug
./gradlew :app:bundleRelease
```

Play App Bundle is unsigned unless `keystore.properties` or `ZETTELDRAW_STORE_*` is set. Signing and Play checklist: [docs/play-store/README.md](docs/play-store/README.md).

APK: `app/build/outputs/apk/debug/app-debug.apk`. `applicationId` is `com.zetteldraw.penpoc`. A Play build signed with the upload key will not install over a debug-signed sideload until that install is removed. Debug builds use committed `app/debug.keystore` (`android` / `androiddebugkey`).

Do not switch the Boox Maven host to HTTPS. SDK: `onyxsdk-pen:1.5.5`, `onyxsdk-device:1.3.6` in `app/build.gradle.kts`. `libonyx_pen_touch_reader.so` is `arm64-v8a`.

## Install on a Go 7 Color II

1. **Settings → More settings → Developer options → USB debugging**.
2. USB, or `adb connect <ip>:5555`.
3. `adb install -r app/build/outputs/apk/debug/app-debug.apk` (or copy the APK to Storage and open it).
4. Open **Zetteldraw**. Draw with the stylus; finger-scroll. Hidden API exemption is already applied in `PenApp`. Do not remove it.

If the screen stays white: confirm stylus-capable Go 7 Color II firmware (not finger-only Go Color 7 Gen 1); `adb logcat | grep -i -e TouchHelper -e onyx -e zetteldraw -e penpoc`.

If `repo.boox.com` is blocked, drop `onyxsdk-pen-1.5.5.aar` in `app/libs/` and point `implementation` at it plus `onyxsdk-device` / `onyxsdk-base`.

## Layout

- `PenApp` — Hidden API bypass required by Onyx on Android 11+.
- `CanvasActivity` — compact top bar, page slots, Link / Move / ⋯.
- `PageScroller` — finger scroll; forwards stylus to the ink surface.
- `PageInkView` — `SurfaceView` + `TouchHelper`; pause/resume, lasso.
- `Lasso` — hit-test, offset, move.
- `InkHistory` — undo / redo, capped at 50.
- `InkRenderer` — freeze strokes and eraser hit-tests.
- `data/BoardRepository` / `RoomBoardRepository` — pages, ink, move, notebooks; `.zdl` log (`InkSheetStore` / `NotebookPaper`).
- `sync/` — `SyncEngine`, `SyncClient`, `SyncWorker` / `SyncScheduler`, `SyncConfig`.
- `server/` — sync, migrations, live-writer lease, web endpoints.
- `web/` — Next.js read-only overview + Hand off.
- `docs/CORRECTNESS.md` — invariants, tests, non-guarantees, Scale.
- `docs/compact-backup.md` — Compact & back-up sidecar / swap gate and R2 drop box.
