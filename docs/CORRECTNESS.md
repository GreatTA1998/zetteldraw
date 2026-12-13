# Correctness: the three irreversible bugs

UI glitches are recoverable. These three are not. This document states what the code **enforces**, which tests lock those claims, and what remains **unguaranteed**. Scale below is heap and payload honesty, not a race proof.

Short version: [README](../README.md#the-only-three-irreversible-bugs).

---

## Why only these three

| Class | Why irreversible |
| --- | --- |
| **1. Corrupted data** | A stroke on the wrong page, a torn log, or a half-applied LWW merge cannot be undone. |
| **2. Lost data from pages** | Move / reorder / tear that drops a page (or files it into the wrong notebook). Intentional Wipe / Delete / Lasso Cut are out of scope. Wipe and Delete offer one Undo window; after it commits, the tear is the stored sheet. |
| **3. Lost data from bad sync / restore** | Empty seeds overwriting cloud, a second Boox pushing while another is live, or Play cutover without a complete S3 backup. Web titles/thumbs alone do not prove ink is safe. |

---

## Concurrency model

| Actor | Thread / job | Writes |
| --- | --- | --- |
| **UI** | Main thread | Viewport, page list, Confirm → queues `saveInk` / `placePageBefore` |
| **Async writer** | Single writer executor in `RoomBoardRepository` | Ink file rename + Room txn; dest rewrite then source flush on Move |
| **WorkManager** | `SyncWorker` | Push from disk/outbox, then pull (`applyPull`) |

Proven impossible (single device, under the locks and fences below):

- A stroke converted with a later scroll/tab viewport than the one it was drawn on (`InkViewport` + navigation fence).
- A cross-notebook Move whose dest is rewritten by pull while `holdFlush` is set.
- A pull that overwrites a page whose local snapshot is still unflushed.
- A push that uploads ink bytes that are not yet on disk.
- A second Google-signed Boox successfully `POST /sync/push` while another device holds the live-writer lease (`403 not_live_writer`).
- Untouched seed notebooks (`updated_at === 0`) clobbering an existing server notebook row.
- Hand off opening while `/web/backup-status` is not ready.
- Hand off opening without live-Boox **Prepare transfer** (or web lost-device confirm).

Not in that list → not claimed. See [Non-guarantees](#non-guarantees).

---

## Bug 1 — Corrupted data (ink correctness)

### Invariants enforced

1. **Stroke ↔ picture at pen-down.** Pen callbacks are ordered on the main thread. A scroll/tab change pauses raw drawing, then applies the new `InkViewport`. Every stroke already queued runs against the old picture.
2. **Bind once.** At conversion, a stroke is attached to the page under its first point and stored in that page’s coordinates. Scroll never rewrites stored points.
3. **Write-behind completeness.** One writer; staged file + `fsync` + atomic rename; under the lock the writer re-checks the snapshot is still newest and the page still live. Deleted/emptied pages are not resurrected by a stuck write.
4. **Sync vs in-flight edit.** Pull skips pages with an unwritten local snapshot. Push sends only ink that is on disk and matches its row.
5. **Whole-log apply (single live writer).** A notebook’s ink log is one object. Live Boox pushes; pull is catch-up. On Hand off / history, conflict shelves the other log whole as a hidden copy — never splits a stroke mid-log.

### Tests that lock this

| Test | Claim |
| --- | --- |
| `InkNavigationTest.aStrokeQueuedBeforeAScrollKeepsTheScrollItWasDrawnAt` | Fence before scroll |
| `InkNavigationTest.strokesQueuedDuringAStallIgnoreTheFlingThatFollows` | Fence under backlog |
| `InkNavigationTest.aStrokeQueuedBeforeATabSwitchStaysOnItsOwnPage` | No notebook leak |
| `InkNavigationTest.scrollingWhileASaveIsStuckOnDiskKeepsEveryStrokeInPlace` | UI ≠ disk stall |
| `WriteBehindTest.saveReturnsAndTheUiKeepsWorkingWhileTheDiskIsStuck` | UI never waits on encode/fsync |
| `WriteBehindTest.undoToBlankWhileTheWriteIsStuckLeavesNoInkBehind` | Stuck write ≠ resurrection |
| `WriteBehindTest.deletingAPageWhileItsWriteIsStuckKeepsItDeleted` | Same for delete |
| `WriteBehindTest.pushOnlySendsLogThatIsOnDisk` | Push ⊆ disk |
| `InkLogApplyTest.holdFlushBlocksEqualLengthReplaceOnly` / `LiveWriterInkPolicyTest.*` | Pull skips held / live sheets |
| `ConflictTest.newerRemoteLogWinsAndLocalLogBecomesHiddenCopy` | LWW keeps loser ink |
| `server/test/unit/lww.test.ts` — `shelves the other log whole and does not split it` | Log atomicity |

### Kill / crash windows

Write-behind means the newest snapshot per page can be lost if the process dies before the writer commits. A crash between file rename and the Room row is adopted on the next push (file wins). These are bounded, not “corruption-free under kill”.

---

## Bug 2 — Lost data from pages (Move / reorder / tear)

### Invariants enforced (single device, Confirm enabled)

| Invariant |
| --- |
| Resolve the slice by **page id**, never a cached `sliceIndex` |
| Cross-notebook: **dest disk rewrite before source tear**; `holdFlush` vs queued `saveInk` |
| Sync **pull** cannot replace a sheet while `holdFlush` |
| Destination is the **open collection** (`collectionId`), not the midline page’s sheet |
| Confirm **disabled while notebook list is loading** |
| Stale midline page from another notebook → **append on dest** |
| `placePageBefore` returns false on refuse; Confirm stays in Move mode |
| Dense Move is atomic onto dest, or rolls back |
| Post-persist invariant log if page missing on dest or still on source |

UI → Confirm → saveInk queue → place (tear + hold under lock) → open dest. Writer → dest rewrite, then source flush. WorkManager → push (disk), then pull (skips `holdFlush` sheets).

### Tests that lock this

| Test | Claim |
| --- | --- |
| `PageMoveSafetyTest.staleSliceIndexStillMovesTheRequestedPageNotItsNeighbor` | Id, not index |
| `PageMoveSafetyTest.crossNotebookPlaceBeforeRemovesSourceOnlyAfterDestHasPage` | Dest-before-source |
| `PageMoveSafetyTest.sameNotebookPlaceBeforeKeepsEveryStrokeIdAndPageCount` | No drop on reorder |
| `PageMoveScratchpadToSubNotebookTest.lastScratchpadPageIntoActionsLifeSubNotebookKeepsPageAndInk` | Nested dest |
| `PageMoveScratchpadToSubNotebookTest.saveInkFlushBeforeDestPersistCannotDropLastScratchpadPage` | holdFlush vs saveInk |
| `PageMoveScratchpadToSubNotebookTest.syncPullDuringHeldCrossNotebookMoveCannotDropPage` | holdFlush vs pull |
| `PageMoveScratchpadToSubNotebookTest.placeIntoHomePageChildIgnoresStaleParentMidlineTarget` | Explicit dest notebook |
| `MovePageTearTest.densePageMovesAtomicallyOntoDoodles` / `PageReorderTest.densePlacePageBeforeKeepsEveryStroke` | Dense atomicity |
| `PageDeleteTest.*` / `WriteBehindTest.deletingAPageWhileItsWriteIsStuckKeepsItDeleted` | Delete tears one slice; Undo restores; sync waits for commit |

### Notebook tree (a notebook that cannot be reached looks lost)

Stored truth is each live `notebooks` row's `parent_id` + fractional `position`.

- **One tree rule** — `RoomBoardRepository.shownParent`: shown under stored parent when that parent is live and the notebook is not above it; otherwise top level. Shown parents cannot loop, so they form a forest with one place per live notebook. `notebooks()` reports these parents; the menu group-bys them.
- **One write** — `placeNotebook(id, parent, before)` (Make top-level, Place under…, menu drag). Refuses slots the menu never offers. Reads the slot from shown siblings. Writes `id`'s row; if stored pointers still lead from `parent` up to `id` (a loop whose ignored pointer sits on that chain), sets that pointer to the top level it already shows at. One transaction. Refusals are pure reads. A slot the notebook already shows in writes nothing. Ink is keyed by notebook id, so no tree write can touch a page.
- **One gesture state** — `NotebookDrag.slot`: where a release now would file the held notebook, or null (outside the panel, own subtree). The mark and the `placeNotebook` call both read it. Hold ends before the menu rebuilds, so follow-up CANCEL meets nothing held and every end of a hold rebuilds the menu once.

| Test | Claim |
| --- | --- |
| `NotebookManagementTest.danglingAndLoopingParentsShowAtTopLevelAndAnyDropRepairsThem` | Dangling/looping pointers read as top level; drops work as shown; nothing listed twice or hidden |
| `NotebookManagementTest.refusedPlacesLeaveEveryRowUntouched` | Every refusal leaves rows byte-identical |
| `NotebookManagementTest.placeReordersAmongSiblingsWithOneFractionalWrite` | One row write; siblings untouched |
| `NotebookDragReorderTest.dropOnSelfOrOwnDescendantWritesNothing` / `releaseOutsideThePanelOrACancelWritesNothing` | A null slot is not a drop |
| `NotebookDragReorderTest.draggingTheOpenNotebookKeepsItOpenWithItsPages` | Tree write never touches ink |
| `NotebookDragReorderTest.notebooksWithDanglingOrLoopingParentsAreListedAtTopLevelAndAreValidTargets` | Menu shows the forest; every listed slot takes a drop |
| `NotebookDragReorderTest.oneTapDismissesTheMenuAfterADrop` | After any end of a hold there is exactly one menu |

---

## Bug 3 — Lost data from bad sync / restore

**One live Boox writes. Cloud backs up. Hand off before a new device can upload.**

| Mechanism | What it prevents |
| --- | --- |
| Live-writer lease + `POST /sync/claim-writer` | Two Google devices both pushing |
| Boox **Prepare transfer** then web **Hand off** (48h window) | Old device keeps writing after cutover starts; web Hand off without device prepare |
| Hand off refused until prepare/lost-device + `backup-status` ready | Cutover without every board + `notebook_log` ink in S3 |
| First sync **pull before push** | Empty Room + seed notebooks uploading first |
| Seeds not queued until after restore pull; server rejects `updated_at === 0` clobber | Seed ids wiping a real cloud notebook |
| `markSynced` only when outbox empty | “Caught up” lie while uploads pending |
| Pull errors on missing S3 ink (cursor does not advance past it) | Silent hydrate with holes |

Safe Play cutover requires: Boox **Prepare transfer** under Google G, web banner **backup ready**, web **Hand off**, Play build same `SYNC_URL`, sign-in as G, then open ink on the new device before discarding Documents.

**Web list/thumbs alone are not a hydrate proof.**

### Tests that lock this

| Test | Claim |
| --- | --- |
| `server/test/unit/writer.test.ts` — `blocks Hand off until Prepare transfer` | Device prepare gate |
| `server/test/unit/writer.test.ts` — `blocks Hand off until backup is ready even after Prepare transfer` | Backup gate |
| `server/test/unit/writer.test.ts` — `Prepare transfer unlocks Hand off; new device can claim` | Ceremony |
| `server/test/unit/writer.test.ts` — `lost-device ack unlocks Hand off without Prepare transfer` | Secondary path |
| `server/test/unit/writer.test.ts` — `assertCanPush rejects a second device while live` | Single writer |
| `server/test/unit/backup-status.test.ts` — `fails when a notebook_log blob is missing even if boards look fine` | Logs in S3 |
| `server/test/unit/lww.test.ts` — `rejects untouched seed placeholders that would clobber a server notebook` | No seed clobber |
| `EnsureUnsyncedQueuedTest.markSyncedOnlyWhenOutboxEmpty` | Caught-up honesty |
| `NotebookManagementTest.seedsLoseToAnyRealEditFromAnotherDevice` | Seeds lose to real data |
| `ConflictTest.missingLogBlobStaysQueued` | Missing ink ≠ silent drop |
| Integration roundtrip — loser ink kept as hidden copy | LWW safety net |

---

## Scale (pages / strokes / heap) — not a race proof

Logical safety under concurrency does **not** claim the Boox can hold an unbounded library. Go 7 Color II–class devices have ~**256 MB** Java heap. Scale failures are usually **OOM** or multi-minute drains.

Prepare/sync used to Base64 the whole `.zdl` into push JSON (~75 MB alloc → OOM). Blobs **> 256 KiB** now use `PUT /sync/blob/:hash` (raw octets, streamed). That removes the Prepare Base64 spike. It does **not** remove in-memory open/replay of the whole log, or pull assembling a full `byte[]` before `applyPull`. Server `bodyLimit` is **256 MB**. Small blobs (≤ 256 KiB) still ride Base64 in JSON.

### What is O(n) today

| Path | Cost in n | Notes |
| --- | --- | --- |
| Open notebook (`ensureSheet` + `NotebookPaper.replay`) | O(log bytes) + O(strokes) | Whole `.zdl` into RAM. Opened sheets are not evicted on tab switch. |
| Pen-up / erase / lasso translate append | O(log bytes) | `append` copies the full in-memory log each record. |
| Writer `flushSheet` | O(log bytes) | Copies log, appends suffix, re-reads entire file for SHA-256 + mirrors. |
| Dense Move (`appendMoved`) | O(taken strokes + dest log growth) | Atomic batch; tear scans strokes intersecting the slice. |
| Sync **push** / Prepare | O(log bytes) I/O, bounded heap for large blobs | `PUT /sync/blob` streams file; one large blob per push round. |
| Sync **pull** | O(log bytes) heap per large blob | Raw fetch into a `byte[]` then apply. |
| Outbox drain time | O(outbox × rounds × blob size) | `PUSH_BATCH = 50`, `MAX_ROUNDS = 1000`; each Scratchpad edit re-uploads the entire log. |
| Lasso hit-test | O(strokes × points × ≤64 verts) | Outline thinned (`MAX_HIT_VERTICES = 64`); paper lasso walks all strokes on the sheet. |
| Eraser | O(all strokes on sheet) | Hits every stroke against the wipe path. |
| Render / scroll | Bounded bitmaps | `BITMAP_CACHE_SIZE = 3`; visible pages only. |

### Envelope: ~100 / ~1 000 / ~10 000

Judgments from code + the streaming fix — not device load-test certificates.

| Scale | Memory / open | Sync payload & Prepare | Hit-test / lasso / erase | Move | Render / scroll | Outbox drain |
| --- | --- | --- | --- | --- | --- | --- |
| **~100 pages**, light–moderate ink | **OK** | **OK** | **OK** | **OK** | **OK** | Seconds–minutes |
| **~1 000 pages** or dense ink (~10–20 MB) | **Degrades** | **OK for Prepare/push heap**; full upload time | **Degrades** | **Degrades**; still both-intact over drop | **Mostly OK** | **Degrades** |
| **~10 000 pages** or tens of MB+ | **Likely fail / severe degrade** | Push path OK-ish; open / pull / flush still OOM risk | **Degrades → unusable** | **Fail risk** | Open/replay may OOM | Drain can take very long |

The append-only `.zdl` only grows between runs of Settings → **Compact & back-up to cloud** ([compact-backup.md](compact-backup.md)). No automatic GC.

### Guaranteed vs degrades vs fails (scale)

| Claim | Status |
| --- | --- |
| Race invariants in Bugs 1–3 while the process stays alive | **Guaranteed** |
| UI never waits on encode/`fsync`/network | **Guaranteed** unless killed by OOM |
| Dense Move does not drop ink mid-append | **Guaranteed** when Move completes without OOM |
| Prepare/push does not Base64 a multi-MB Scratchpad into JSON | **Guaranteed** for blobs **> 256 KiB** |
| Sync / Prepare / open succeed for arbitrary library size | **Not guaranteed** |
| Lasso/erase stay interactive at 10k strokes | **Not guaranteed** — degrades (O(n)) |
| Render stays O(visible pages) | **Mostly guaranteed** — cache size 3; opening still pays full replay |
| Streaming upload of large ink | **Landed** — remaining gap is streaming decode/open/pull-apply |

---

## Tip ship / sync routes

**Never ship an APK that calls a new `/sync/*` route until that route is live on production.** Production sync is the Cloudflare Worker. Redeploy that Worker before the APK.

```bash
cd server && npm run smoke:prod
# scripts/smoke-sync-prod.sh against https://zetteldraw-sync.eltonlin1998.workers.dev
# Pass = unauthenticated 401/403. Fail = 404 (not deployed).
```

After the sync Worker is deployed, re-run the smoke before bumping `versionCode`.

---

## Non-guarantees

| Non-guarantee | Why |
| --- | --- |
| Multi-device concurrent editing of one notebook without Hand off | Whole-log LWW; hidden conflict copy. Not CRDT merge. |
| Kill after dest rewrite, before source flush | Brief duplicate on disk possible; not silent drop. |
| Crash in the write-behind window | Newest unflushed snapshot per page can be lost. |
| Unbounded library size | Open/replay keeps whole `.zdl` + strokes; flush re-reads full file; pull materializes large blobs as `byte[]`. |
| Web titles / thumbs ⇒ restore-safe | Metadata and cached PNGs ≠ `notebook_logs` in S3. |
| Partial outbox + uninstall | Pending uploads die with the app data. |
| Missing S3 objects | Pull refuses to advance until a device that still has the file re-pushes. |
| Documents mirror auto-import after uninstall | Written on pull; manual last resort only. |
| Instant first paint after Play install | Cold start / first sync delay. |
| Intentional Wipe / Delete / Lasso Cut | By design. Wipe and Delete are undoable until the snackbar window commits. |
| Pre-v63 misfiles already synced | Wrong-dest Moves from older tip may still sit in a parent notebook. |
| SDK fence microsecond edge | Pen-up at the exact instant a scroll starts; firmware may deliver or drop an in-progress stroke. |
