# Architecture

zetteldraw has one notebook implementation: Boox's Java code in `app/src/main/java`.
The Boox app runs it on Android. The web companion runs the same classes,
compiled to WebAssembly with TeaVM (`shared/engine`, built by
`scripts/build-web-engine.sh`), in a Web Worker on top of the browser's
origin-private file system (OPFS). Both clients talk to the sync Worker
(`workers/sync`, gates in `shared/sync`) with the same protocol.

## Who owns notebook state

| State | Owner | Written by |
| --- | --- | --- |
| A notebook's ink and pages | its `.zdl` log file (`/zd/ink/…` in OPFS, app storage on Boox) | Boox's `NotebookPaper` / `InkSheetStore` |
| Notebooks, links, sync cursor, **outbox** | `rows.bin` in OPFS (Room on Boox) | Boox's `RoomBoardRepository` through `WebDatabase` |
| The cloud copy | Postgres rows plus R2 blobs | the sync Worker, only from the live writer's push |
| Which device may write | `live_writers` (lease) | the sync Worker's lease gates |

Nothing else holds notebook state. React state holds what the engine returned
for the open notebook (`heldPaper()`) so the canvas can draw it; it is a copy
that the next engine reply replaces. A stroke being drawn is pixels until
pen-up. Page cards paint from it at their on-screen pixel size while they are
near the viewport and drop their canvas when they leave: there is no bitmap
cache.

## Layers

```
React UI (web/src/components)        rendering only
  └─ @/engine (web/src/engine/index.ts)   public API: the only import the UI may use
       └─ engine worker (worker.ts)         one queue, posts replies after Boox returns
            └─ Engine.java (TeaVM wasm)       thin JS exports over Boox's classes
                 └─ RoomBoardRepository, SyncEngine, NotebookPaper (app/src/main/java, shared with Boox)
                      └─ java.io.File → OpfsFileSystem → storage.ts (OPFS sync access handles)
                      └─ java.net.URL → XhrConnection → http.ts (sync protocol over XHR)
```

Web-only code is rendering (`page-ink-canvas.tsx`, `page-grid.tsx`, …), the
storage adapter (`storage.ts`, `OpfsFileSystem`, `WebDatabase`), auth
(`/api/session`, the Google sign-in), and HTTP (`http.ts`, `XhrConnection`).
ESLint enforces the boundary: outside `src/engine`, imports of `@/engine/*`
and use of `navigator.storage` fail the lint, and CI runs the lint
(`.github/workflows/web.yml`).

## A write is acknowledged only after it is on disk

1. The UI calls an `@/engine` function and waits for its promise. Toasts,
   the new page grid and the viewer all come from that reply.
2. The worker runs one engine call at a time (`enqueue`), so no read sees a
   half-applied write and nothing is evicted mid-call.
3. Boox's repository applies the change. Ink goes to the notebook's log with
   `appendLog` and a flush (`flushInk`, which `Engine` checks after strokes
   and new pages). Rows and their outbox entries go to `rows.bin`: every
   outermost transaction writes the whole snapshot to a staged file, flushes
   it, and renames it over the old one. In `storage.ts` a rename is one
   durable index write to the alternate index file, so a crash leaves the
   old or the new snapshot, never a mix.
4. Only then does the engine return and the worker post the reply.

If any step fails the promise rejects with a readable message and the UI shows
it; nothing was acknowledged. Page delete is the one held write: Boox keeps
the tear in memory for the Undo toast and writes it at `commitDelete`. A reload
before that keeps the page.

The outbox is a table in `rows.bin`, so it survives reloads, crashes and
offline periods. The page never asks "leave page?"; the next start pushes the
outbox.

## Memory is a cache that can be dropped at any instant

Open notebooks are Boox `InkSheetStore` sheets. `Engine.fit()` keeps the open
notebook plus the least recently used others up to 64 MB of log bytes and
evicts the rest with `evictSheet` (`InkSheetStore.invalidate`). Eviction is
safe at any point between engine calls because:

- after a call returns, a sheet holds no bytes that are not in its log file
  (Boox keeps only the unflushed tail in memory, and that tail is empty once
  the call flushed);
- Boox's `evictIfFlushed` refuses any sheet with unflushed bytes or a held
  flush, which covers the one held change, a pending page delete;
- reopening a notebook replays its log from disk with `ensureSheet`, the same
  path a cold start takes.

So killing the tab, evicting, or reloading at any moment loses nothing that
was acknowledged. `evictNotebooks()` exists so tests can force it.

## Moving a page into a notebook that is not open

`movePageToNotebook` uses Boox's own path. If the destination is not resident,
`moveOntoClosedNotebook` scans only the tail of its log (`scanTail`), appends
the moved page as EXTEND plus APPEND records to the destination file, reads it
back to verify, and only then tears the page out of the source. If anything
fails before the tear, the destination append is rolled back and the source
is unchanged. A crash between the verified append and the tear leaves the page
in both notebooks, never in neither. The move is acknowledged after both logs
and the outbox are written. No notebook is loaded for it.

## Why the copies cannot drift

- **One writing tab per browser.** The engine runs only in the tab that holds
  the Web Lock `zetteldraw-engine`. "Switch editing here" steals it: the
  old tab's worker is terminated and its OPFS handles close before the new
  tab opens them.
- **One writer per account.** A browser becomes the writer by Hand off, which
  binds the cloud lease to its device id (`live_writers.cloud_device_id`,
  migration 0010). The sync Worker accepts pushes only from the live writer.
  A Boox or browser that is not the writer is frozen and read-only, as on
  Boox; its "Refresh copy" restores the cloud copy and refuses while its
  outbox is not empty.
- **Restore before claim.** A fresh browser restores the cloud library before
  it may write (Boox's `SyncEngine` google mode), and Hand off starts from a
  fresh restore. Taking over from a lost browser warns that the old browser's
  unsynced outbox stays behind.
- **Same code.** Log format, page cut rules, ordering keys and sync are the
  Boox classes, not a web port.

The lease states and gates are unchanged; `shared/sync/test/lease-gates.test.ts`
and `invariants.test.ts` cover them.

## Sync: one loop, one owner per fact

Sync is Boox's `SyncEngine.run()` on both clients. Each fact it acts on has
one owner, changed in the same step as the data it describes:

1. **Which ink this device holds: the log's `.zdl` file.** Only
   `RoomBoardRepository.applyPull` downloads ink. For each live pulled log it
   takes the page's inline body, else nothing when the file already hashes to
   the log's `ink_hash`, else `GET /sync/blob`. No stored hash takes part.
2. **A body lands before its row.** The file is written inside the step that
   then commits the row, so after any failure every body that arrived is on
   disk and (1) skips it.
3. **Which rows were pulled: the cursor.** It is in `rows.bin` and moves in the
   commit of a page's last log. A pass pulls from the cursor, so an applied
   page is never pulled again and a failed page downloads only what did not
   land (2).
4. **Who pulls: restoring or non-writer devices.** A live Google writer is
   push-only (I-8). A restore ends when the server says no pages are left.
5. **What to push: the outbox.** Local writes add rows, and each pass
   re-queues rows the server never accepted (rev 0). An accepted push removes
   a row unless it changed in flight.

So an idle live writer makes no blob request (it does not pull, and its
outbox is empty), and an interrupted restore downloads each log once.
`RestorePullHeapTest` pins (1)–(3).

6. **Who writes: one browser, or the Boox.** While `cloud_live`, `cloud_device_id`
   is that browser. Claim and push refresh `last_seen_at`, and the seat is held
   for three minutes from that heartbeat. Closing the tab releases the seat
   only when the id is this browser (best effort, under the per-account lock,
   that row only). Expiry fences a holder that never released. Another browser
   takes the seat only by Hand off from this signed-in account, which sets the
   id and fences the old one. A `device_live` Boox lease is not a cloud seat
   and the web cannot release it. `lease-gates.test.ts` pins the fence.

**When to run.** `Result.more` is the only "run again now": a pass that stops
at its page budget with pages left sets it. A web call can create only the
files `storage.ts` opened before it, so the web gives each pass one page of
`PULL_LIMIT` (12) logs, at most two new files each, within the 48 open slots.
The worker runs again at once while `more`, 1.5 s after a write, and every
minute otherwise. Boox runs every page in one pass.

## Known limits

- Every account shares Boox's Scratchpad log id
  (`NotebookPaper.SCRATCHPAD_ID`) and the default notebooks' name-based ids.
  The server keys ownership by row id, so a second account cannot sync those
  rows once another account owns them. This affects Boox and the web alike:
  the refused row stays in the outbox, each pass retries it, and the web
  shows the refusal as a sync error.
- TeaVM's output is not byte-for-byte reproducible (two items can swap
  order), so `web/public/engine` is built by `npm run dev` / `npm run build`
  and is not committed.
