package com.zetteldraw.penpoc.data;

import android.util.Log;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.Notebook;
import com.zetteldraw.penpoc.data.db.BoardEntity;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.OutboxEntry;
import com.zetteldraw.penpoc.data.db.PageLinkEntity;
import com.zetteldraw.penpoc.data.db.SyncState;
import com.zetteldraw.penpoc.data.db.ZettelDao;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Room + ink files. One lock guards the database rows, the ink directory's
 * committed files and the shared {@link Board} cache, and it is only ever
 * held for short metadata work: no ink encoding, no fsync'd data write, no
 * mirror I/O and no network happens while it is held.
 *
 * <p>Ink-log <em>open / remote apply / length / disk write</em> live in
 * {@link InkSheetStore} (+ {@link InkLogApply}). Notebook / link / legacy
 * board pull LWW lives in {@link MetaPullApply}. This class keeps board
 * projection, <em>one</em> Move/Reorder spine ({@link #placePageBefore}), and pull
 * orchestration.
 *
 * <p>Ink saves are Ready-only write-behind: {@code page.paper != null} queues
 * {@link InkSheetStore#flushSheetOrFalse}. Ready {@code .zdl} / LOG is the only
 * ink SoT — no BoardStore JSON import, no {@code .zdi} page files, no BOARD
 * outbox. Live push-only never adopts remote ink; catch-up is Ready
 * {@code notebook_logs} only. Documents index catalogs Ready {@code .zdl} only.
 */
public final class RoomBoardRepository implements BoardRepository, SyncStore {
    /** Ink logs actually replayed (a cache hit does not count). Concurrent ensures must share one. */
    public static final AtomicInteger logReplays = new AtomicInteger();
    private static final String TAG = "zd-repo";

    private final ZettelDatabase db;
    private final ZettelDao dao;
    private final InkFileStore ink;
    private final InkMirror mirror;
    private final Executor writer;
    private final Executor mirrorExecutor;
    private final Executor ui;
    private final LongSupplier clock;

    private final Object lock = new Object();
    private final HashMap<String, Board> cache = new HashMap<>();
    private final AtomicBoolean indexPending = new AtomicBoolean();
    private long lastQueuedAt;
    private final CopyOnWriteArrayList<Runnable> remoteListeners = new CopyOnWriteArrayList<>();
    private final Object refreshLock = new Object();
    private int remoteBatchDepth;
    private boolean refreshChanged;
    private boolean refreshPosted;

    /**
     * Ink-log sheet SoT (Ready + remote apply + length + disk write). Move/tear
     * orchestration still calls into it under {@link #lock}.
     */
    private final InkSheetStore sheetStore;
    /** Notebook / link meta LWW during pull (exception shelf). */
    private final MetaPullApply metaPull;
    private int knownPageWidth = NotebookPaper.PAGE_WIDTH;
    private int knownPageHeight;
    /** Sync-pass ink policy; default catch-up so unit tests can adopt. */
    private volatile SyncStore.InkPullPolicy inkPullPolicy = SyncStore.InkPullPolicy.CATCH_UP;
    /** Prepare-gate hashes already PUT to the sync host (meta-only push). */
    private final HashSet<String> remoteInkHashes = new HashSet<>();
    /** At most one deferred wipe or delete (Undo snackbar). Null when idle. */
    private PendingDelete pendingDelete;

    public RoomBoardRepository(ZettelDatabase db, InkFileStore ink, InkMirror mirror,
                               Executor background, Executor ui, LongSupplier clock) {
        this(db, ink, mirror, background, background, ui, clock);
    }

    /**
     * {@code writer} must run tasks one at a time in order (a single thread);
     * it owns ink writes. {@code mirrorExecutor} runs the Documents mirror and
     * index, which may be much slower than app-private storage.
     */
    public RoomBoardRepository(ZettelDatabase db, InkFileStore ink, InkMirror mirror,
                               Executor writer, Executor mirrorExecutor, Executor ui, LongSupplier clock) {
        this.db = db;
        this.dao = db.dao();
        this.ink = ink;
        this.mirror = mirror;
        this.writer = writer;
        this.mirrorExecutor = mirrorExecutor;
        this.ui = ui;
        this.clock = clock;
        synchronized (lock) {
            lastQueuedAt = dao.maxQueuedAt();
            db.runInTransaction(this::seedNotebooks);
            int inked = 0;
            List<BoardEntity> live = dao.liveBoardsForIndex();
            for (BoardEntity row : live) {
                if (row.inkHash != null) {
                    inked++;
                }
            }
            SyncState state = dao.syncState();
            LaunchLog.mark("storage ready: " + dao.liveNotebooks().size() + " notebooks, " + live.size()
                    + " pages (" + inked + " inked), outbox " + dao.outboxCount() + ", sync cursor "
                    + (state == null ? "none" : state.cursor));
        }
        this.sheetStore = new InkSheetStore(new SheetDeps());
        this.metaPull = new MetaPullApply(new MetaDeps());
    }

    /** Bridge for {@link MetaPullApply} — Room/outbox stay here. */
    private final class MetaDeps implements MetaPullApply.Deps {
        @Override public ZettelDao dao() { return RoomBoardRepository.this.dao; }
        @Override public boolean pendingOutbox(String entity, String id) {
            return pendingLocked(entity, id);
        }
    }

    /** Bridge for {@link InkSheetStore} — keeps Room/outbox/mirror in this class. */
    private final class SheetDeps implements InkSheetStore.Deps {
        @Override public Object lock() { return RoomBoardRepository.this.lock; }
        @Override public ZettelDao dao() { return RoomBoardRepository.this.dao; }
        @Override public ZettelDatabase db() { return RoomBoardRepository.this.db; }
        @Override public InkFileStore ink() { return RoomBoardRepository.this.ink; }
        @Override public LongSupplier clock() { return RoomBoardRepository.this.clock; }
        @Override public boolean pendingLog(String sheetId) {
            return pendingLocked(OutboxEntry.LOG, sheetId);
        }
        @Override public void queueLogUpsert(String sheetId) {
            queueLocked(OutboxEntry.LOG, sheetId, OutboxEntry.UPSERT);
        }
        @Override public void mirrorLog(String sheetId) {
            RoomBoardRepository.this.mirrorLog(sheetId);
        }
        @Override public boolean allowRemoteInkAdopt() {
            return RoomBoardRepository.this.allowRemoteInkAdopt();
        }
        @Override public boolean claimAdopt() {
            return RoomBoardRepository.this.inkPullPolicy() == SyncStore.InkPullPolicy.CLAIM_ADOPT;
        }
        @Override
        public void bindPaperToBoards(String sheetId, NotebookPaper paper) {
            for (Board board : cache.values()) {
                if (sheetId.equals(board.sheetId)) {
                    board.paper = paper;
                }
            }
        }
    }

    // region BoardRepository

    @Override
    public List<NotebookInfo> notebooks() {
        synchronized (lock) {
            LinkedHashMap<String, NotebookEntity> live = liveById();
            ArrayList<NotebookInfo> result = new ArrayList<>();
            for (NotebookEntity row : live.values()) {
                result.add(new NotebookInfo(row.id, row.title, shownParent(live, row), row.archived));
            }
            return result;
        }
    }

    /**
     * Ready projection only (greenfield L4). Empty until {@link #ensureSheet}
     * installs a Ready sheet. BoardEntity rows are identity / blank slots —
     * never a paint/list SoT.
     */
    @Override
    public List<Board> pages(String notebookId) {
        synchronized (lock) {
            if (notebookId != null) {
                NotebookEntity notebook = dao.notebook(notebookId);
                if (notebook == null || notebook.deletedAt != null) {
                    return new ArrayList<>();
                }
            }
            InkSheetStore.OpenSheet sheet = sheetStore.get(NotebookPaper.sheetId(notebookId));
            if (sheet != null && sheet.ready) {
                return projectLocked(notebookId, sheet.paper);
            }
            return new ArrayList<>();
        }
    }

    @Override
    public boolean isSheetReady(String notebookId) {
        return sheetStore.isSheetReady(notebookId);
    }

    /**
     * Ready-only: queue {@link InkSheetStore#flushSheetOrFalse} when
     * {@code page.paper != null}. Paper-null calls are a no-op (no BoardEntity
     * {@code .zdi} write-behind) — UI + Move/tear already hold paper on open.
     */
    @Override
    public void saveInk(Board page) {
        if (page == null) {
            return;
        }
        if (page.paper == null) {
            LaunchLog.mark("saveInk refused; not Ready (no BoardEntity write-behind)");
            return;
        }
        writer.execute(() -> sheetStore.flushSheetOrFalse(page.sheetId));
    }

    /** {@link #saveInk} on the caller: true once the stroke is in the log on disk. */
    public boolean flushInk(Board page) {
        return page != null && page.paper != null && sheetStore.flushSheetOrFalse(page.sheetId);
    }

    @Override
    public boolean placePageBefore(String boardId, String beforeBoardId) {
        if (beforeBoardId == null) {
            return false;
        }
        Board before;
        synchronized (lock) {
            before = cache.get(beforeBoardId);
        }
        String dest = before == null ? null : notebookIdOfSheet(before.sheetId);
        return placePageBefore(boardId, beforeBoardId, dest);
    }

    @Override
    public boolean placePageBefore(String boardId, String beforeBoardId, String destNotebookId) {
        if (boardId == null || boardId.equals(beforeBoardId)) {
            return false;
        }
        Board moving;
        Board before;
        synchronized (lock) {
            moving = cache.get(boardId);
            before = beforeBoardId == null ? null : cache.get(beforeBoardId);
        }
        if (moving == null || moving.paper == null) {
            LaunchLog.mark("place-before refused: missing source board or paper");
            return false;
        }
        String destSheetId = NotebookPaper.sheetId(destNotebookId);
        if (knownPageHeight > 0) {
            ensureSheet(destNotebookId, knownPageWidth, knownPageHeight);
        }
        synchronized (lock) {
            // A rewrite would persist a held tear; end the Undo window first.
            commitPendingDeleteLocked();
            InkSheetStore.OpenSheet dest = sheetStore.get(destSheetId);
            int sourceIndex = moving.paper.indexOfSliceId(boardId);
            if (dest == null || !dest.ready || sourceIndex < 0) {
                LaunchLog.mark("place-before refused: dest not ready or source missing"
                        + " destReady=" + (dest != null && dest.ready)
                        + " sourceIndex=" + sourceIndex);
                return false;
            }
            // Same notebook only when the source already lives on the *destination*
            // sheet — never when a stale on-screen target shares the source paper.
            boolean sameNotebook = moving.paper == dest.paper
                    && java.util.Objects.equals(moving.sheetId, destSheetId);
            // null before, or stale cross-notebook target → append.
            boolean append = beforeBoardId == null
                    || (!sameNotebook && (before == null || before.paper != dest.paper))
                    || (before != null && dest.paper.indexOfSliceId(beforeBoardId) < 0);
            int beforeIndex = append ? -1 : dest.paper.indexOfSliceId(beforeBoardId);
            if (!append && beforeIndex < 0) {
                return false;
            }
            if (append && sameNotebook) {
                int last = dest.paper.sliceCount() - 1;
                if (last < 0 || sourceIndex == last) {
                    return false;
                }
            }
            String sourceSheetId = moving.sheetId;
            int destStrokes = dest.paper.strokes().size();
            try {
                // One paper spine: same-paper tearMove* reorders; cross tears.
                if (append) {
                    moving.paper.tearMoveAfter(sourceIndex, dest.paper, dest.paper.sliceCount() - 1);
                } else {
                    moving.paper.tearMoveBefore(sourceIndex, dest.paper, beforeIndex);
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "place page failed; left sheets unchanged", e);
                LaunchLog.mark("place-before failed; left unchanged: " + e.getMessage());
                return false;
            }
            boolean lost = dest.paper.indexOfSliceId(boardId) < 0;
            boolean crossBroken = !sameNotebook && (dest.paper.strokes().size() < destStrokes
                    || moving.paper.indexOfSliceId(boardId) >= 0);
            if (lost || crossBroken) {
                LaunchLog.mark("place-before postflight failed"
                        + " lost=" + lost
                        + " sourceStillHas=" + (moving.paper.indexOfSliceId(boardId) >= 0));
                if (!sameNotebook) {
                    // Memory may be torn; hold flushes and reload from disk.
                    sheetStore.setPairFlushHeld(sourceSheetId, destSheetId, true);
                    writer.execute(() -> reloadPairFromDiskAndRelease(sourceSheetId, destSheetId));
                }
                return false;
            }
            syncSliceIndex(dest.paper, boardId);
            if (!sameNotebook) {
                syncAllSliceIndices(moving.paper);
            }
            // One persist spine: hold → dest rewrite → verify → release → (cross) flush.
            sheetStore.setPairFlushHeld(sourceSheetId, destSheetId, true);
            final String movedId = boardId;
            final String destNb = destNotebookId;
            final String sourceNb = notebookIdOfSheet(sourceSheetId);
            final boolean cross = !sameNotebook;
            // Sync writers (tests) see verify/restore before this returns; async tips
            // still return after the memory tear and rely on reload-on-failure.
            boolean[] persisted = {true};
            writer.execute(() -> {
                persisted[0] = persistPlaceSheets(destSheetId, sourceSheetId,
                        cross ? movedId : null);
                if (persisted[0] && cross) {
                    assertMoveLandedOrLog(movedId, destNb, sourceNb);
                }
            });
            return persisted[0];
        }
    }

    /**
     * Move onto the end of a notebook that is not open, without opening it:
     * scan its page list on disk, append the page's records, verify the file,
     * and only then flush the source tear. A log the scan cannot read takes
     * the replaying path ({@link #placePageBefore}) instead.
     */
    private boolean moveOntoClosedNotebook(String boardId, String destNotebookId) {
        String destSheetId = NotebookPaper.sheetId(destNotebookId);
        File destFile = ink.logFile(destSheetId);
        NotebookPaper.Tail tail = null;
        try {
            tail = destFile.isFile() ? NotebookPaper.scanTail(destFile) : null;
        } catch (IOException e) {
            Log.w(TAG, "closed move scan failed " + destSheetId, e);
        }
        if (tail == null) {
            return knownPageHeight > 0 && ensureSheet(destNotebookId, knownPageWidth, knownPageHeight)
                    && placePageBefore(boardId, null, destNotebookId);
        }
        String sourceSheetId;
        byte[] records;
        synchronized (lock) {
            Board moving = cache.get(boardId);
            int sourceIndex = moving == null || moving.paper == null ? -1 : moving.paper.indexOfSliceId(boardId);
            NotebookEntity destRow = destNotebookId == null ? null : dao.notebook(destNotebookId);
            boolean destLive = destNotebookId == null || (destRow != null && destRow.deletedAt == null);
            if (sourceIndex < 0 || !destLive || !sheetStore.claimClosedAppendLocked(destSheetId)) {
                LaunchLog.mark("closed move refused: source missing or dest opening " + boardId);
                return false;
            }
            commitPendingDeleteLocked();
            sourceSheetId = moving.sheetId;
            try {
                records = moving.paper.tearMoveOntoEnd(sourceIndex, tail.origin());
            } catch (RuntimeException e) {
                LaunchLog.mark("closed move failed; left unchanged: " + e.getMessage());
                sheetStore.finishClosedAppend(destSheetId);
                return false;
            }
            sheetStore.setSheetFlushHeld(sourceSheetId, true);
            syncAllSliceIndices(moving.paper);
            moving.paper = null;
            moving.sheetId = destSheetId;
            moving.sliceIndex = -1;
        }
        NotebookPaper.Tail before = tail;
        boolean[] persisted = {true};
        writer.execute(() -> {
            try {
                persisted[0] = persistOntoClosed(destSheetId, destNotebookId, before, records, sourceSheetId, boardId);
            } finally {
                sheetStore.finishClosedAppend(destSheetId);
            }
        });
        return persisted[0];
    }

    /** Writer thread: destination append, verify, else roll it back; then the source tear. */
    private boolean persistOntoClosed(String destSheetId, String destNotebookId, NotebookPaper.Tail before,
                                      byte[] records, String sourceSheetId, String pageId) {
        File destFile = ink.logFile(destSheetId);
        boolean landed = false;
        try {
            if (destFile.length() != before.length()) {
                throw new IOException("destination changed since the scan");
            }
            ink.appendLog(destSheetId, records);
            NotebookPaper.Tail after = NotebookPaper.scanTail(destFile);
            List<String> ids = after == null ? List.of() : after.sliceIds();
            landed = after != null && after.length() == before.length() + records.length
                    && ids.size() == before.sliceIds().size() + 1 && pageId.equals(ids.get(ids.size() - 1));
            if (!landed) {
                ink.truncateLog(destSheetId, before.length());
            }
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "closed move dest write failed " + destSheetId, e);
            try {
                if (destFile.length() > before.length()) {
                    ink.truncateLog(destSheetId, before.length());
                }
            } catch (IOException restore) {
                Log.e(TAG, "closed move dest rollback failed " + destSheetId, restore);
            }
        }
        if (!landed) {
            LaunchLog.mark("closed move: dest did not land page=" + pageId + "; source not torn on disk");
            sheetStore.reloadSheetFromDisk(sourceSheetId, knownPageHeight);
            sheetStore.setSheetFlushHeld(sourceSheetId, false);
            return false;
        }
        try {
            String hash = InkFileStore.sha256File(destFile);
            synchronized (lock) {
                sheetStore.noteClosedLogLocked(destSheetId, destNotebookId, (int) destFile.length(), hash);
            }
        } catch (IOException e) {
            Log.e(TAG, "closed move dest hash failed " + destSheetId, e);
        }
        mirrorLog(destSheetId);
        sheetStore.setSheetFlushHeld(sourceSheetId, false);
        return sheetStore.flushSheetOrFalse(sourceSheetId);
    }

    /**
     * Drop a notebook's in-memory paper when everything in it is on disk.
     * Memory is a cache of the log: the next {@link #ensureSheet} rebuilds it.
     */
    public boolean evictSheet(String notebookId) {
        String sheetId = NotebookPaper.sheetId(notebookId);
        synchronized (lock) {
            if (!sheetStore.evictIfFlushed(notebookId)) {
                return false;
            }
            for (Board board : cache.values()) {
                if (sheetId.equals(board.sheetId)) {
                    board.paper = null;
                    board.sliceIndex = -1;
                }
            }
            return true;
        }
    }

    /**
     * After dest-first persist: dest log must still name the page; source must not.
     * Logs loudly if invariants break (does not throw on the writer thread).
     */
    private void assertMoveLandedOrLog(String pageId, String destNotebookId, String sourceNotebookId) {
        synchronized (lock) {
            InkSheetStore.OpenSheet dest = sheetStore.get(NotebookPaper.sheetId(destNotebookId));
            InkSheetStore.OpenSheet source = sheetStore.get(NotebookPaper.sheetId(sourceNotebookId));
            boolean onDest = dest != null && dest.ready && dest.paper.indexOfSliceId(pageId) >= 0;
            boolean onSource = source != null && source.ready && source.paper.indexOfSliceId(pageId) >= 0;
            if (!onDest || onSource) {
                LaunchLog.mark("place-before INVARIANT BROKEN page=" + pageId
                        + " onDest=" + onDest + " onSource=" + onSource);
                Log.e(TAG, "place-before invariant broken page=" + pageId
                        + " onDest=" + onDest + " onSource=" + onSource);
            }
        }
    }

    /** Refresh the Board.sliceIndex for this id after a tear/reorder. */
    private void syncSliceIndex(NotebookPaper paper, String boardId) {
        if (paper == null || boardId == null) {
            return;
        }
        Board board = cache.get(boardId);
        if (board == null) {
            return;
        }
        int index = paper.indexOfSliceId(boardId);
        board.paper = paper;
        board.sliceIndex = index;
        if (index >= 0) {
            board.paperOrigin = paper.origin(index);
            board.slicePx = paper.heightAt(index);
        }
    }

    /** Reseat every cached board that still lives on this paper (by slice id). */
    private void syncAllSliceIndices(NotebookPaper paper) {
        if (paper == null) {
            return;
        }
        for (int i = 0; i < paper.sliceCount(); i++) {
            syncSliceIndex(paper, paper.sliceId(i));
        }
    }

    /**
     * Writer thread: dest-first rewrite for same-nb reorder and cross-nb Move.
     * Cross-notebook: verify dest on disk before source flush. Dest failure →
     * restore preimage when possible and reload pair from disk.
     *
     * @return false when dest did not land; memory reloaded from disk
     */
    private boolean persistPlaceSheets(String destSheetId, String sourceSheetId, String movedPageId) {
        byte[] destBackup = null;
        if (movedPageId != null) {
            try {
                destBackup = ink.readLog(destSheetId);
            } catch (IOException e) {
                Log.w(TAG, "dest preimage read failed " + destSheetId, e);
            }
        }
        if (!sheetStore.rewriteSheetOrFalse(destSheetId)) {
            LaunchLog.mark("place-before dest rewrite failed; source not torn on disk");
            Log.e(TAG, "place-before dest rewrite failed; source not torn on disk");
            reloadPairFromDiskAndRelease(sourceSheetId, destSheetId);
            return false;
        }
        if (movedPageId != null && !sheetStore.verifySheetContainsPage(destSheetId, movedPageId)) {
            Log.e(TAG, "place-before dest verify failed page=" + movedPageId);
            File parked = null;
            try {
                if (destBackup != null) {
                    ink.writeLog(destSheetId, destBackup);
                } else {
                    parked = ink.quarantineLog(destSheetId);
                }
            } catch (IOException e) {
                Log.e(TAG, "dest preimage restore failed " + destSheetId, e);
            }
            LaunchLog.mark("place-before dest verify failed page=" + movedPageId + "; source not torn on disk, dest "
                    + (destBackup != null ? "preimage restored" : "parked → " + parked));
            reloadPairFromDiskAndRelease(sourceSheetId, destSheetId);
            return false;
        }
        sheetStore.setPairFlushHeld(sourceSheetId, destSheetId, false);
        if (!Objects.equals(sourceSheetId, destSheetId)) {
            sheetStore.flushSheetOrFalse(sourceSheetId);
        }
        return true;
    }

    /** Pre-tear disk wins; restore memory and drop holdFlush. */
    private void reloadPairFromDiskAndRelease(String sourceSheetId, String destSheetId) {
        sheetStore.reloadSheetFromDisk(sourceSheetId, knownPageHeight);
        sheetStore.reloadSheetFromDisk(destSheetId, knownPageHeight);
        sheetStore.setPairFlushHeld(sourceSheetId, destSheetId, false);
    }

    /** Notebook id for a sheet id ({@code null} = Scratchpad). */
    private String notebookIdOfSheet(String sheetId) {
        if (sheetId == null || NotebookPaper.SCRATCHPAD_ID.equals(sheetId)) {
            return null;
        }
        return sheetId;
    }

    /**
     * Cross-notebook Move for callers that only know the dest notebook id.
     * Ready pages only — {@link #placePageBefore} (same spine as the UI Move
     * menu). Unmigrated / paper-null ids refuse; open via {@link #ensureSheet}
     * first so Move never reseats BoardEntity rows beside Ready.
     */
    @Override
    public boolean movePageToNotebook(String boardId, String notebookId) {
        Board moving;
        synchronized (lock) {
            moving = cache.get(boardId);
        }
        String sourceNotebookId = moving == null ? null : notebookIdOfSheet(moving.sheetId);
        boolean sourceOpen = moving != null && moving.paper != null;
        if (moving != null && !sourceOpen && moving.sheetId != null && knownPageHeight > 0
                && ensureSheet(sourceNotebookId, knownPageWidth, knownPageHeight)) {
            pages(sourceNotebookId);
        }
        if (moving == null || moving.paper == null) {
            LaunchLog.mark("movePageToNotebook refused: not Ready " + boardId);
            return false;
        }
        if (!isSheetReady(notebookId) && !Objects.equals(moving.sheetId, NotebookPaper.sheetId(notebookId))) {
            boolean moved = moveOntoClosedNotebook(boardId, notebookId);
            if (!sourceOpen) {
                evictSheet(sourceNotebookId);
            }
            return moved;
        }
        if (knownPageHeight > 0) {
            ensureSheet(notebookId, knownPageWidth, knownPageHeight);
        }
        if (!isSheetReady(notebookId)) {
            LaunchLog.mark("movePageToNotebook refused: dest not Ready " + notebookId);
            return false;
        }
        return placePageBefore(boardId, null, notebookId);
    }

    @Override
    public Board createPage(String notebookId) {
        if (knownPageHeight > 0) {
            ensureSheet(notebookId, knownPageWidth, knownPageHeight);
        }
        synchronized (lock) {
            String sheetId = NotebookPaper.sheetId(notebookId);
            InkSheetStore.OpenSheet sheet = sheetStore.get(sheetId);
            if (sheet == null || !sheet.ready || sheet.paper == null) {
                LaunchLog.mark("createPage refused: not Ready "
                        + (notebookId == null ? "scratchpad" : notebookId));
                return null;
            }
            commitPendingDeleteLocked();
            String id = sheet.paper.appendBlankPage();
            Board board = cache.get(id);
            if (board == null) {
                board = new Board(id, clock.getAsLong());
                cache.put(id, board);
            }
            board.paper = sheet.paper;
            board.sheetId = sheetId;
            board.sliceIndex = sheet.paper.sliceCount() - 1;
            board.paperOrigin = sheet.paper.origin(board.sliceIndex);
            board.slicePx = sheet.paper.heightAt(board.sliceIndex);
            board.strokes.clear();
            writer.execute(() -> sheetStore.flushSheetOrFalse(sheetId));
            return board;
        }
    }

    @Override
    public long readyLogBytes(String notebookId) {
        String sheetId = NotebookPaper.sheetId(notebookId);
        synchronized (lock) {
            InkSheetStore.OpenSheet sheet = sheetStore.get(sheetId);
            if (sheet != null && sheet.ready && sheet.paper != null) return sheet.paper.logLength();
        }
        File file = ink.logFile(sheetId);
        return file.isFile() ? file.length() : 0L;
    }

    /**
     * Wipe with the same one-slot undo window as delete: snapshot, tear the
     * slice ink, hold flush so disk stays pre-wipe until commit.
     */
    @Override
    public boolean wipePage(String boardId) {
        return holdTear(boardId, true);
    }

    /**
     * Tear-delete with a one-slot undo window: hold flush so disk/outbox stay
     * pre-delete until {@link #commitPendingDelete}. A new tear commits any
     * prior pending first. Only the open sheet that holds the page is touched.
     */
    @Override
    public boolean deletePage(String boardId) {
        return holdTear(boardId, false);
    }

    /** Shared wipe/delete: memory tear, holdFlush, one pending undo payload. */
    private boolean holdTear(String boardId, boolean wipe) {
        if (boardId == null) {
            return false;
        }
        synchronized (lock) {
            commitPendingDeleteLocked();
            InkSheetStore.OpenSheet sheet = readySheetHoldingLocked(boardId);
            if (sheet == null) {
                LaunchLog.mark((wipe ? "wipePage" : "deletePage") + " refused: not Ready " + boardId);
                return false;
            }
            NotebookPaper.State before = sheet.paper.snapshot();
            int slice = sheet.paper.indexOfSliceId(boardId);
            if (wipe) {
                sheet.paper.tearWipe(slice);
            } else {
                sheet.paper.tearDelete(slice);
            }
            sheetStore.setSheetFlushHeld(sheet.sheetId, true);
            syncAllSliceIndices(sheet.paper);
            pendingDelete = new PendingDelete(boardId, sheet, before, wipe);
            return true;
        }
    }

    @Override
    public boolean undoPendingDelete() {
        synchronized (lock) {
            PendingDelete pending = pendingDelete;
            if (pending == null) {
                return false;
            }
            pendingDelete = null;
            sheetStore.setSheetFlushHeld(pending.sheet.sheetId, false);
            InkSheetStore.OpenSheet open = sheetStore.get(pending.sheet.sheetId);
            if (open != pending.sheet || open.paper != pending.paper) {
                LaunchLog.mark("undo delete refused: sheet replaced " + pending.pageId);
                return false;
            }
            pending.paper.restore(pending.before);
            syncAllSliceIndices(pending.paper);
            return true;
        }
    }

    @Override
    public void commitPendingDelete() {
        synchronized (lock) {
            commitPendingDeleteLocked();
        }
    }

    private void commitPendingDeleteLocked() {
        PendingDelete pending = pendingDelete;
        if (pending == null) {
            return;
        }
        pendingDelete = null;
        String sheetId = pending.sheet.sheetId;
        sheetStore.setSheetFlushHeld(sheetId, false);
        if (!pending.wipe) {
            tombstoneLinksTouchingLocked(pending.pageId);
        }
        writer.execute(() -> sheetStore.flushSheetOrFalse(sheetId));
    }

    /** The open Ready sheet whose paper has this slice id, or null. Caller holds {@link #lock}. */
    private InkSheetStore.OpenSheet readySheetHoldingLocked(String boardId) {
        for (Map.Entry<String, InkSheetStore.OpenSheet> entry : sheetStore.entrySet()) {
            InkSheetStore.OpenSheet sheet = entry.getValue();
            if (sheet.ready && sheet.paper != null && sheet.paper.indexOfSliceId(boardId) >= 0) {
                return sheet;
            }
        }
        return null;
    }

    /** A committed delete takes its links with it. */
    private void tombstoneLinksTouchingLocked(String pageId) {
        if (pageId == null) {
            return;
        }
        long now = clock.getAsLong();
        for (PageLinkEntity row : dao.liveLinksTouching(pageId)) {
            row.deletedAt = now;
            row.updatedAt = now;
            PageLinkEntity stored = row;
            db.runInTransaction(() -> {
                dao.upsertPageLink(stored);
                queueLocked(OutboxEntry.LINK, stored.id, OutboxEntry.DELETE);
            });
        }
    }

    @Override
    public PageLink createLink(String sourceId, String targetId) {
        if (sourceId == null || targetId == null || sourceId.equals(targetId)) {
            return null;
        }
        synchronized (lock) {
            if (dao.liveLink(sourceId, targetId) != null) {
                return null;
            }
            long now = clock.getAsLong();
            PageLinkEntity row = new PageLinkEntity();
            row.id = UUID.randomUUID().toString();
            row.sourceId = sourceId;
            row.targetId = targetId;
            row.createdAt = now;
            row.updatedAt = now;
            db.runInTransaction(() -> {
                dao.upsertPageLink(row);
                queueLocked(OutboxEntry.LINK, row.id, OutboxEntry.UPSERT);
            });
            return new PageLink(row.id, row.sourceId, row.targetId);
        }
    }

    @Override
    public List<PageLink> linksTouching(String pageId) {
        synchronized (lock) {
            ArrayList<PageLink> out = new ArrayList<>();
            if (pageId == null) {
                return out;
            }
            for (PageLinkEntity row : dao.liveLinksTouching(pageId)) {
                out.add(new PageLink(row.id, row.sourceId, row.targetId));
            }
            return out;
        }
    }

    @Override
    public PagePlace placeOf(String pageId) {
        if (pageId == null) {
            return null;
        }
        PagePlace found = placeIn(null, pageId);
        if (found != null) {
            return found;
        }
        for (NotebookInfo info : notebooks()) {
            found = placeIn(info.id(), pageId);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Looks the id up in this notebook. A closed sheet is read from its log on
     * disk and stays closed: a link must not replay (and keep Ready) the whole
     * library — that OOM'd every open of a notebook holding such a link.
     */
    private PagePlace placeIn(String notebookId, String pageId) {
        if (knownPageHeight > 0 && !isSheetReady(notebookId)) {
            NotebookPaper.Tail tail;
            try {
                tail = NotebookPaper.scanTail(ink.logFile(NotebookPaper.sheetId(notebookId)));
            } catch (IOException e) {
                return null;
            }
            if (tail != null) {
                int index = tail.sliceIds().indexOf(pageId);
                return index < 0 ? null : new PagePlace(notebookId, index, tail.sliceIds().size());
            }
            ensureSheet(notebookId, knownPageWidth, knownPageHeight);
        }
        List<Board> list = pages(notebookId);
        for (int i = 0; i < list.size(); i++) {
            if (pageId.equals(list.get(i).id)) {
                return new PagePlace(notebookId, i, list.size());
            }
        }
        return null;
    }

    @Override
    public NotebookInfo createNotebook(String title) {
        return createNotebook(title, null);
    }

    @Override
    public NotebookInfo createNotebook(String title, String parentId) {
        String clean = cleanTitle(title);
        if (clean == null) {
            return null;
        }
        synchronized (lock) {
            if (parentId != null) {
                NotebookEntity parent = dao.notebook(parentId);
                if (parent == null || parent.deletedAt != null) {
                    return null;
                }
            }
            long now = clock.getAsLong();
            NotebookEntity row = new NotebookEntity();
            row.id = UUID.randomUUID().toString();
            row.title = clean;
            row.parentId = parentId;
            row.position = Positions.after(dao.lastNotebookPosition());
            row.createdAt = now;
            row.updatedAt = now;
            saveNotebookQueued(row);
            return new NotebookInfo(row.id, row.title, row.parentId, false);
        }
    }

    @Override
    public void setNotebookArchived(String notebookId, boolean archived) {
        synchronized (lock) {
            NotebookEntity row = dao.notebook(notebookId);
            if (row == null || row.deletedAt != null || row.archived == archived) {
                return;
            }
            row.archived = archived;
            row.updatedAt = clock.getAsLong();
            saveNotebookQueued(row);
        }
    }

    @Override
    public void renameNotebook(String notebookId, String title) {
        String clean = cleanTitle(title);
        if (clean == null) {
            return;
        }
        synchronized (lock) {
            NotebookEntity row = dao.notebook(notebookId);
            if (row == null || row.deletedAt != null || row.title.equals(clean)) {
                return;
            }
            row.title = clean;
            row.updatedAt = clock.getAsLong();
            saveNotebookQueued(row);
        }
    }

    @Override
    public void deleteNotebook(String notebookId) {
        // One return spine with pull-delete: Ready migrate + Move only.
        // BoardEntity reseat is gone — Ready-only Scratchpad ignores it anyway.
        if (!returnReadyPagesToScratchpad(notebookId)) {
            LaunchLog.mark("deleteNotebook refused: pages not returned " + notebookId);
            return;
        }
        synchronized (lock) {
            NotebookEntity row = dao.notebook(notebookId);
            if (row == null || row.deletedAt != null) {
                return;
            }
            long now = clock.getAsLong();
            row.deletedAt = now;
            row.updatedAt = now;
            String promoteTo = row.parentId;
            db.runInTransaction(() -> {
                dao.upsertNotebook(row);
                queueLocked(OutboxEntry.NOTEBOOK, row.id, OutboxEntry.DELETE);
                promoteChildrenLocked(notebookId, promoteTo);
            });
            forgetDeletedNotebookUiLocked(notebookId);
            scheduleIndex();
        }
    }

    /**
     * Move Ready paper slices onto Scratchpad (same spine as the Move menu)
     * before a notebook tombstone — local delete or winning remote pull-delete.
     * Ensures first. Returns false when ensure fails while inked BoardEntity
     * rows remain (local delete refuses; pull still tombstones).
     */
    private boolean returnReadyPagesToScratchpad(String notebookId) {
        if (notebookId == null) {
            return true;
        }
        NotebookEntity local = dao.notebook(notebookId);
        // Empty install / already-deleted cloud tombstone: no local sheet to Move.
        if (local == null || local.deletedAt != null) {
            LaunchLog.mark("returnReady skipped (no local sheet) for deleted notebook " + notebookId);
            return true;
        }
        int height = knownPageHeight > 0 ? knownPageHeight : 800;
        if (!ensureSheet(notebookId, knownPageWidth, height)) {
            // Genuine ensure failure (OOM, corrupt leave-intact, …) — keep cause.
            Throwable cause = openFailure();
            String why = cause == null
                    ? "unknown"
                    : cause.getClass().getSimpleName()
                            + (cause.getMessage() == null || cause.getMessage().isEmpty()
                                    ? ""
                                    : ": " + cause.getMessage());
            LaunchLog.mark("returnReady refused: ensure failed " + notebookId + " (" + why + ")");
            return false;
        }
        ensureSheet(null, knownPageWidth, height);
        // Every Ready slice is real — blank Create-new-page slices return too.
        ArrayList<String> ids = new ArrayList<>();
        for (Board page : pages(notebookId)) {
            ids.add(page.id);
        }
        for (String id : ids) {
            if (!movePageToNotebook(id, null)) {
                LaunchLog.mark("returnReady Move failed " + id + " from " + notebookId);
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a pulled notebook tombstone would win LWW (same gate as
     * {@link MetaPullApply#applyRemoteNotebook}). Ready-return runs before the
     * locked apply — {@link #pages} refuses deleted notebooks.
     */
    private boolean remoteNotebookDeleteWins(NotebookEntity remote) {
        if (remote == null || remote.id == null || remote.deletedAt == null) {
            return false;
        }
        synchronized (lock) {
            NotebookEntity local = dao.notebook(remote.id);
            if (local != null && local.deletedAt != null) {
                return false;
            }
            if (local != null && (remote.rev <= local.rev
                    || (pendingLocked(OutboxEntry.NOTEBOOK, remote.id)
                    && !Lww.remoteWins(local.updatedAt, remote.updatedAt)))) {
                return false;
            }
            return true;
        }
    }

    /** Drop Ready sheet after a notebook is tombstoned. */
    private void forgetDeletedNotebookUiLocked(String notebookId) {
        sheetStore.invalidate(notebookId);
    }

    // endregion

    // region SyncStore

    /**
     * Three steps so ink files are read without the lock: pick rows (locked),
     * read their files (unlocked), then keep only boards whose row did not
     * change in between (locked). A board that changed stays queued for the
     * next round.
     */
    @Override
    public PushBatch pendingPush(int limit) {
        PushBatch batch = new PushBatch();
        ArrayList<NotebookLogEntity> logs = new ArrayList<>();
        synchronized (lock) {
            for (OutboxEntry entry : dao.outboxBatch(limit)) {
                // One pick spine: load row or drop stale outbox; remember queuedAt early
                // (attach may still drop log after disk stage).
                if (OutboxEntry.NOTEBOOK.equals(entry.entity)) {
                    takeQueued(entry, dao::notebook, batch.notebooks::add, batch);
                } else if (OutboxEntry.LOG.equals(entry.entity)) {
                    takeQueued(entry, dao::notebookLog, logs::add, batch);
                } else if (OutboxEntry.LINK.equals(entry.entity)) {
                    takeQueued(entry, dao::pageLink, batch.links::add, batch);
                } else {
                    // Unknown / historical entity rows (incl. old BOARD) — drop.
                    dao.deleteOutbox(entry.entity, entry.id);
                }
            }
        }
        // At most one large on-disk blob per batch (Boox heap) — unless already on host.
        boolean[] haveLarge = {false};
        HashMap<String, byte[]> smallBlobs = new HashMap<>();
        HashMap<String, File> largeBlobs = new HashMap<>();
        ArrayList<NotebookLogEntity> logsKept = new ArrayList<>();
        for (NotebookLogEntity row : logs) {
            if (stagePushBlob(row.id, row.inkHash, row.deletedAt, ink.logFile(row.id), haveLarge, smallBlobs, largeBlobs, this::readLogQuietly, this::isRemoteInkHashKnown)) {
                logsKept.add(row);
            }
        }
        synchronized (lock) {
            for (NotebookLogEntity seen : logsKept) {
                NotebookLogEntity row = dao.notebookLog(seen.id);
                if (row == null || !sameInkOutbox(seen.inkHash, seen.deletedAt, seen.updatedAt, seen.rev, row.inkHash, row.deletedAt, row.updatedAt, row.rev)) continue;
                if (!attachPushBlob(row.id, row.inkHash, smallBlobs, largeBlobs, batch, (hash, bytes) -> {
                    row.inkHash = hash; row.inkBytes = bytes; dao.upsertNotebookLog(row);
                })) continue;
                File inkFile = ink.logFile(row.id);
                if (row.deletedAt == null && inkFile.isFile() && row.inkBytes != inkFile.length()) {
                    row.inkBytes = inkFile.length();
                    dao.upsertNotebookLog(row);
                }
                batch.logs.add(row);
            }
        }
        return batch;
    }

    /**
     * Outbox pick: load entity or delete the stale row. Remembers {@code queuedAt}
     * so push results can drop the outbox only when unchanged mid-flight.
     */
    private <T> void takeQueued(OutboxEntry entry, Function<String, T> load,
                                Consumer<T> keep, PushBatch batch) {
        T row = load.apply(entry.id);
        if (row == null) {
            dao.deleteOutbox(entry.entity, entry.id);
            return;
        }
        keep.accept(row);
        batch.queuedAt.put(entry.entity + ":" + entry.id, entry.queuedAt);
    }

    /** A pulled log's unverified body (applyPull checks its hash after replay), or null when it has none or its {@code .zdl} already holds it. */
    private byte[] pulledBody(PullPage page, NotebookLogEntity remote, Blobs blobs) throws IOException {
        if (remote.inkHash == null || remote.deletedAt != null) {
            return null;
        }
        byte[] bytes = page.blobs.get(remote.inkHash);
        if (bytes == null) {
            if (remote.inkHash.equals(sheetStore.localInkLogHash(remote.id))) {
                return null;
            }
            bytes = blobs.get(remote.inkHash);
        }
        if (bytes == null) {
            throw new IOException("bad ink log for " + remote.id);
        }
        return bytes;
    }

    /**
     * False = defer: another large blob already claimed this batch's single large slot.
     * Hashes already on the sync host stay meta-only (no slot, no body) so Prepare
     * Syncing changes can push dozens of Ready logs in one round.
     */
    private static boolean stagePushBlob(String id, String inkHash, Long deletedAt, File file, boolean[] haveLarge, HashMap<String, byte[]> small, HashMap<String, File> large, Function<String, byte[]> reader, java.util.function.Predicate<String> remoteKnown) {
        if (inkHash == null || deletedAt != null || !file.exists() || remoteKnown.test(inkHash)) return true;
        if (file.length() > SyncStore.INLINE_BLOB_MAX_BYTES) {
            if (haveLarge[0]) return false;
            haveLarge[0] = true;
            large.put(id, file);
            return true;
        }
        byte[] bytes = reader.apply(id);
        if (bytes != null) small.put(id, bytes);
        return true;
    }

    private static boolean attachPushBlob(String id, String inkHash, HashMap<String, byte[]> small, HashMap<String, File> large, PushBatch batch, BiConsumer<String, Long> repairHash) {
        byte[] bytes = small.get(id);
        if (bytes != null) {
            String actual = InkFileStore.sha256(bytes);
            if (!actual.equals(inkHash)) repairHash.accept(actual, (long) bytes.length);
            batch.blobs.put(actual, bytes);
            return true;
        }
        File largeFile = large.get(id);
        if (largeFile == null) return true;
        try {
            String actual = InkFileStore.sha256File(largeFile);
            if (!actual.equals(inkHash)) repairHash.accept(actual, largeFile.length());
            batch.blobFiles.put(actual, largeFile);
            return true;
        } catch (IOException e) {
            LaunchLog.mark("pendingPush hash failed " + id + ": " + e.getMessage());
            return false;
        }
    }

    private static boolean sameInkOutbox(String aHash, Long aDeleted, long aUpdated, long aRev, String bHash, Long bDeleted, long bUpdated, long bRev) {
        return Objects.equals(aHash, bHash) && Objects.equals(aDeleted, bDeleted) && aUpdated == bUpdated && aRev == bRev;
    }

    @Override
    public void applyPushResults(PushBatch batch, List<PushResult> results) {
        synchronized (lock) {
            db.runInTransaction(() -> {
                for (PushResult result : results) {
                    Long queuedAt = batch.queuedAt.get(result.entity() + ":" + result.id());
                    if (queuedAt == null) {
                        continue;
                    }
                    switch (result.status()) {
                        case PushResult.APPLIED:
                        case PushResult.CONFLICT_WON:
                            setRevLocked(result.entity(), result.id(), result.rev());
                            // fall through — drop outbox when unchanged (won or lost)
                        case PushResult.CONFLICT_LOST:
                            // Server kept its row and shelved ours. Record the
                            // restamped rev so a rev-0 log is not queued forever
                            // when Prepare does not pull.
                            setRevLocked(result.entity(), result.id(), result.rev());
                            dao.deleteOutboxIfUnchanged(result.entity(), result.id(), queuedAt);
                            break;
                        default:
                            break;
                    }
                }
            });
        }
    }

    @Override
    public long pullCursor() {
        synchronized (lock) {
            SyncState state = dao.syncState();
            return state == null ? 0L : state.cursor;
        }
    }

    public long localInkLogBytes(String sheetId) {
        return sheetStore.localInkLogBytes(sheetId);
    }

    public String localInkLogHash(String sheetId) {
        return sheetStore.localInkLogHash(sheetId);
    }

    private record LogSnap(String id, String inkHash, long inkBytes, long rev, File file, String label) {}

    @Override
    public List<LiveLogEntry> localLiveLogs() {
        ArrayList<LogSnap> snaps = new ArrayList<>();
        synchronized (lock) {
            for (NotebookLogEntity row : dao.liveNotebookLogs()) {
                if (row.deletedAt != null || row.conflictOf != null) continue;
                snaps.add(new LogSnap(row.id, row.inkHash, row.inkBytes, row.rev,
                        ink.logFile(row.id), notebookLogLabel(row)));
            }
        }
        ArrayList<LiveLogEntry> out = new ArrayList<>();
        ArrayList<LiveLogEntry> drifted = new ArrayList<>();
        for (LogSnap snap : snaps) {
            if (!snap.file.isFile() || snap.file.length() == 0) continue;
            try {
                long len = snap.file.length();
                String hash = InkFileStore.sha256File(snap.file);
                LiveLogEntry entry = new LiveLogEntry(snap.id, hash, len, snap.file, snap.label, snap.rev);
                out.add(entry);
                if (!hash.equals(snap.inkHash) || snap.inkBytes != len) drifted.add(entry);
            } catch (IOException e) {
                LaunchLog.mark("localLiveLogs hash failed " + snap.id + ": " + e.getMessage());
            }
        }
        if (!drifted.isEmpty()) {
            long now = System.currentTimeMillis();
            synchronized (lock) {
                db.runInTransaction(() -> {
                    for (LiveLogEntry entry : drifted) {
                        NotebookLogEntity row = dao.notebookLog(entry.id());
                        if (row == null || row.deletedAt != null || row.conflictOf != null) continue;
                        if (!entry.inkHash().equals(row.inkHash) || row.inkBytes != entry.inkBytes()) {
                            row.inkHash = entry.inkHash();
                            row.inkBytes = entry.inkBytes();
                            row.updatedAt = now;
                            dao.upsertNotebookLog(row);
                        }
                    }
                });
            }
        }
        return out;
    }

    /** Same label Compact &amp; Prepare show in Settings progress. */
    private String notebookLogLabel(NotebookLogEntity row) {
        if (row.notebookId == null) {
            return "Scratchpad";
        }
        NotebookEntity notebook = dao.notebook(row.notebookId);
        return notebook == null || notebook.title.isEmpty() ? row.notebookId : notebook.title;
    }

    @Override
    public int queueLogsForUpload(java.util.Collection<String> logIds) {
        if (logIds == null || logIds.isEmpty()) return 0;
        synchronized (lock) {
            int[] added = {0};
            db.runInTransaction(() -> {
                for (String id : logIds) {
                    if (id != null && queueIfAbsent(OutboxEntry.LOG, id)) added[0]++;
                }
            });
            if (added[0] > 0) LaunchLog.mark("queueLogsForUpload added " + added[0] + " outbox rows");
            return added[0];
        }
    }

    @Override
    public void rememberRemoteInkHash(String hash) {
        if (hash != null && !hash.isEmpty()) remoteInkHashes.add(hash);
    }

    @Override
    public void clearRemoteInkHashes() {
        remoteInkHashes.clear();
    }

    @Override
    public boolean isRemoteInkHashKnown(String hash) {
        return hash != null && remoteInkHashes.contains(hash);
    }

    @Override
    public int tombstoneLiveLogsMissingFiles() {
        synchronized (lock) {
            int[] n = {0};
            long now = System.currentTimeMillis();
            db.runInTransaction(() -> {
                for (NotebookLogEntity row : dao.liveNotebookLogs()) {
                    if (row.deletedAt != null || row.conflictOf != null) {
                        continue;
                    }
                    File file = ink.logFile(row.id);
                    if (file.isFile() && file.length() > 0) {
                        continue;
                    }
                    row.deletedAt = now;
                    row.updatedAt = now;
                    dao.upsertNotebookLog(row);
                    queueIfAbsent(OutboxEntry.LOG, row.id);
                    n[0]++;
                }
            });
            if (n[0] > 0) {
                LaunchLog.mark("tombstoneLiveLogsMissingFiles " + n[0]);
            }
            return n[0];
        }
    }

    /**
     * Log blobs are verified and staged (fsync'd) before the lock is taken.
     * Remote BOARD ink is ignored — Hand-off requires Ready-cover; catch-up
     * restores via {@code notebook_logs} only.
     */
    /** A page that carries every body it needs inline. */
    public void applyPull(PullPage page) throws IOException {
        applyPull(page, hash -> null);
    }

    @Override
    public void applyPull(PullPage page, Blobs blobs) throws IOException {
        // Same Ready return as local deleteNotebook — before tombstone so
        // pages() still sees the sheet.
        for (NotebookEntity remote : page.notebooks) {
            if (remoteNotebookDeleteWins(remote)) {
                returnReadyPagesToScratchpad(remote.id);
            }
        }
        // One log at a time: replay + apply + drop refs. Staging a full pull
        // page of papers OOMs a 256MB Boox restore. Defer cursor until logs land.
        ArrayList<NotebookLogEntity> logs = new ArrayList<>(page.logs);
        long cursor = page.cursor;
        page.logs.clear();
        page.cursor = 0;
        applyPullLocked(page, java.util.Collections.emptyMap());
        for (int i = 0; i < logs.size(); i++) {
            NotebookLogEntity remote = logs.get(i);
            byte[] bytes = pulledBody(page, remote, blobs);
            HashMap<String, InkSheetStore.StagedLog> one = new HashMap<>(1);
            if (bytes != null) {
                NotebookPaper paper = NotebookPaper.replay(bytes);
                if (!paper.acceptsHash(bytes, remote.inkHash)) throw new IOException("blob hash mismatch for " + remote.inkHash);
                one.put(remote.id, new InkSheetStore.StagedLog(bytes, paper));
            }
            PullPage single = new PullPage();
            single.logs.add(remote);
            single.cursor = i == logs.size() - 1 ? cursor : 0;
            applyPullLocked(single, one);
            one.clear();
        }
        if (logs.isEmpty() && cursor > 0) {
            page.cursor = cursor;
            applyPullLocked(page, java.util.Collections.emptyMap());
        }
        if (!page.isEmpty() || !logs.isEmpty()) {
            boolean post;
            synchronized (refreshLock) {
                refreshChanged = true;
                post = remoteBatchDepth == 0 && !refreshPosted;
                refreshPosted |= post;
            }
            if (post) {
                ui.execute(this::deliverRemoteChanges);
            }
        }
    }

    @Override
    public void setInkPullPolicy(InkPullPolicy policy) {
        inkPullPolicy = policy == null ? InkPullPolicy.CATCH_UP : policy;
    }

    @Override
    public InkPullPolicy inkPullPolicy() {
        return inkPullPolicy;
    }

    /**
     * Sync calls this around a whole pass so its pulled pages reach the
     * screen as one refresh at the end, not one per page.
     */
    @Override
    public void beginRemoteBatch() {
        synchronized (refreshLock) {
            remoteBatchDepth++;
        }
    }

    @Override
    public void endRemoteBatch() {
        boolean post;
        synchronized (refreshLock) {
            remoteBatchDepth = Math.max(0, remoteBatchDepth - 1);
            post = remoteBatchDepth == 0 && refreshChanged && !refreshPosted;
            refreshPosted |= post;
        }
        if (post) {
            ui.execute(this::deliverRemoteChanges);
        }
    }

    /**
     * UI thread, at most one queued at a time: tells each screen to reload.
     * Ready ink lands via {@link InkSheetStore} under the pull lock; screens
     * re-project with {@link #pages} — no BoardEntity stroke swap.
     */
    private void deliverRemoteChanges() {
        synchronized (refreshLock) {
            refreshPosted = false;
            refreshChanged = false;
        }
        LaunchLog.mark("sync result on screen: " + remoteListeners.size() + " screens refreshed");
        for (Runnable listener : remoteListeners) {
            listener.run();
        }
    }

    @Override
    public void addRemoteChangeListener(Runnable listener) {
        if (listener != null) {
            remoteListeners.addIfAbsent(listener);
        }
    }

    @Override
    public void removeRemoteChangeListener(Runnable listener) {
        remoteListeners.remove(listener);
    }

    private void applyPullLocked(PullPage page, Map<String, InkSheetStore.StagedLog> stagedLogs)
            throws IOException {
        synchronized (lock) {
            // Omitted-blob policy lives in InkSheetStore (hash match ⇒ keep local).
            ArrayList<Runnable> mirrorOps = new ArrayList<>();
            try {
                db.runInTransaction(() -> {
                    try {
                        for (NotebookEntity remote : page.notebooks) {
                            metaPull.applyRemoteNotebook(remote);
                            NotebookEntity now = dao.notebook(remote.id);
                            if (now != null && now.deletedAt != null) {
                                // Ready slices already Moved in applyPull; children +
                                // UI forget match local deleteNotebook.
                                promoteChildrenLocked(remote.id, now.parentId);
                                forgetDeletedNotebookUiLocked(remote.id);
                            }
                        }
                        // Ready .zdl is the only remote ink SoT on catch-up / Hand-off.
                        for (NotebookLogEntity remote : page.logs) {
                            sheetStore.applyRemoteLogLocked(remote, stagedLogs, mirrorOps);
                        }
                        for (PageLinkEntity remote : page.links) {
                            metaPull.applyRemoteLink(remote);
                        }
                        SyncState state = dao.syncState();
                        if (state == null) {
                            state = new SyncState();
                        }
                        state.cursor = Math.max(state.cursor, page.cursor);
                        dao.upsertSyncState(state);
                    } catch (IOException e) {
                        throw new PullFailed(e);
                    }
                });
            } catch (PullFailed e) {
                throw (IOException) e.getCause();
            }
            for (Runnable op : mirrorOps) {
                op.run();
            }
            if (!page.isEmpty()) {
                scheduleIndex();
            }
        }
    }

    @Override
    public void markSynced(long now) {
        synchronized (lock) {
            SyncState state = dao.syncState();
            if (state == null) {
                state = new SyncState();
            }
            state.lastOkAt = now;
            dao.upsertSyncState(state);
        }
    }

    @Override
    public int outboxSize() {
        synchronized (lock) {
            return dao.outboxCount();
        }
    }

    @Override
    public String unfinishedPrepareChange() {
        synchronized (lock) {
            java.util.List<OutboxEntry> batch = dao.outboxBatch(1);
            if (batch.isEmpty()) return "";
            OutboxEntry entry = batch.get(0);
            if (OutboxEntry.LOG.equals(entry.entity)) {
                NotebookLogEntity row = dao.notebookLog(entry.id);
                String label = row == null ? entry.id : notebookLogLabel(row);
                return label + " log " + entry.id;
            }
            if (OutboxEntry.NOTEBOOK.equals(entry.entity)) {
                NotebookEntity row = dao.notebook(entry.id);
                String label = row == null || row.title.isEmpty() ? entry.id : row.title;
                return "notebook " + label;
            }
            return entry.entity + " " + entry.id;
        }
    }

    /** Newest outbox {@code queued_at}, or 0 when empty — Prepare outcome watermark only. */
    public long maxOutboxQueuedAt() {
        synchronized (lock) {
            return dao.maxQueuedAt();
        }
    }

    @Override
    public long lastSyncedAt() {
        synchronized (lock) {
            SyncState state = dao.syncState();
            return state == null || state.lastOkAt == null ? 0L : state.lastOkAt;
        }
    }

    @Override
    public boolean isRestoring() {
        synchronized (lock) {
            SyncState state = dao.syncState();
            return state != null && state.restoring;
        }
    }

    @Override
    public void setRestoring(boolean restoring) {
        synchronized (lock) {
            SyncState state = dao.syncState();
            if (state == null) {
                state = new SyncState();
            }
            if (state.restoring == restoring) {
                return;
            }
            state.restoring = restoring;
            dao.upsertSyncState(state);
            LaunchLog.mark(restoring ? "restore freeze on" : "restore freeze off");
        }
    }

    @Override
    public int liveNotebookCount() {
        synchronized (lock) {
            return dao.liveNotebooks().size();
        }
    }

    @Override
    public int livePageCountPeek() {
        synchronized (lock) {
            int pages = 0;
            for (NotebookLogEntity log : dao.liveNotebookLogs()) {
                if (log.deletedAt != null || log.conflictOf != null) {
                    continue;
                }
                pages += NotebookPaper.peekSliceCount(ink.logFile(log.id));
            }
            return pages;
        }
    }

    /**
     * Settings → Compact over every live ink log. Blocks the calling background
     * thread for the whole pass; the gate that keeps live ink safe is {@link InkCompaction}.
     */
    public InkCompaction.Report compact(Consumer<String> progress) {
        LinkedHashMap<String, String> labels = new LinkedHashMap<>();
        synchronized (lock) {
            for (NotebookLogEntity row : dao.liveNotebookLogs()) {
                labels.put(row.id, notebookLogLabel(row));
            }
        }
        return new InkCompaction(sheetStore, ink, writer, progress).run(labels);
    }

    @Override
    public void queuePlaceholderSeedsForUpload() {
        synchronized (lock) {
            db.runInTransaction(() -> {
                // Restore pull adopted cloud rows (rev > 0): drop leftover local
                // seeds instead of uploading them on top of the library.
                boolean cloud = false;
                for (NotebookEntity row : dao.liveNotebooks()) {
                    if (row.rev > 0) {
                        cloud = true;
                        break;
                    }
                }
                for (Notebook notebook : Notebook.values()) {
                    NotebookEntity row = dao.notebook(notebook.uuid);
                    if (row == null || !isUntouchedSeed(row)) {
                        continue;
                    }
                    if (cloud) {
                        dao.deleteOutbox(OutboxEntry.NOTEBOOK, row.id);
                        dao.deleteNotebookRow(row.id);
                    } else {
                        queueIfAbsent(OutboxEntry.NOTEBOOK, row.id);
                    }
                }
            });
        }
    }

    @Override
    public int ensureUnsyncedQueued() {
        synchronized (lock) {
            int[] added = {0};
            db.runInTransaction(() -> {
                for (NotebookEntity row : dao.liveNotebooks()) {
                    // Skip untouched install seeds — restore pull must win first.
                    if (isUntouchedSeed(row)) {
                        continue;
                    }
                    if (row.rev == 0 && queueIfAbsent(OutboxEntry.NOTEBOOK, row.id)) {
                        added[0]++;
                    }
                }
                for (NotebookLogEntity row : dao.liveNotebookLogs()) {
                    if (row.rev == 0 && row.inkHash != null
                            && queueIfAbsent(OutboxEntry.LOG, row.id)) {
                        added[0]++;
                    }
                }
                for (PageLinkEntity row : dao.livePageLinks()) {
                    if (row.rev == 0 && queueIfAbsent(OutboxEntry.LINK, row.id)) {
                        added[0]++;
                    }
                }
            });
            if (added[0] > 0) {
                LaunchLog.mark("ensureUnsyncedQueued added " + added[0] + " outbox rows");
            }
            return added[0];
        }
    }

    @Override
    public int queueNestedNotebooksForUpload() {
        synchronized (lock) {
            int[] added = {0};
            db.runInTransaction(() -> {
                for (NotebookEntity row : dao.liveNotebooks()) {
                    if (row.parentId == null || row.deletedAt != null) {
                        continue;
                    }
                    if (queueIfAbsent(OutboxEntry.NOTEBOOK, row.id)) {
                        added[0]++;
                    }
                }
            });
            if (added[0] > 0) {
                LaunchLog.mark("queueNestedNotebooksForUpload added " + added[0] + " outbox rows");
            }
            return added[0];
        }
    }

    /** Queue upsert when no outbox row yet — one gate for seed / unsynced / nested backfill. */
    private boolean queueIfAbsent(String entity, String id) {
        if (dao.outbox(entity, id) != null) {
            return false;
        }
        queueLocked(entity, id, OutboxEntry.UPSERT);
        return true;
    }

    // endregion

    // region internals

    private static String cleanTitle(String title) {
        if (title == null) {
            return null;
        }
        String t = title.trim().replaceAll("\\s+", " ");
        return t.isEmpty() ? null : t;
    }

    /**
     * Live notebooks whose parent is {@code notebookId} take {@code newParent}
     * (null is top-level). Their position and pages stay. Each repair is queued.
     */
    private void promoteChildrenLocked(String notebookId, String newParent) {
        long now = clock.getAsLong();
        for (NotebookEntity child : dao.liveNotebooks()) {
            if (!notebookId.equals(child.parentId)) {
                continue;
            }
            child.parentId = newParent;
            child.updatedAt = now;
            dao.upsertNotebook(child);
            queueLocked(OutboxEntry.NOTEBOOK, child.id, OutboxEntry.UPSERT);
        }
    }

    /** Live rows by id in list order (position, id): the one read the tree rules below walk. */
    private LinkedHashMap<String, NotebookEntity> liveById() {
        LinkedHashMap<String, NotebookEntity> live = new LinkedHashMap<>();
        for (NotebookEntity row : dao.liveNotebooks()) {
            live.put(row.id, row);
        }
        return live;
    }

    /**
     * True when {@code id} is {@code from} or above it along stored parents.
     * Only live rows are followed and a repeat ends the walk, so a dangling or
     * looping chain is just a chain that ends.
     */
    private static boolean isAbove(Map<String, NotebookEntity> live, String id, String from) {
        HashSet<String> seen = new HashSet<>();
        for (NotebookEntity up = live.get(from); up != null && seen.add(up.id); up = live.get(up.parentId)) {
            if (up.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The one tree rule. A notebook is shown under its stored parent when that
     * parent is live and the notebook is not above it; otherwise at top level.
     * Shown parents can hold no loop (a member of one is above its own parent),
     * so they form a forest with one place per live notebook, however the
     * stored pointers were left by sync.
     */
    private static String shownParent(Map<String, NotebookEntity> live, NotebookEntity row) {
        return live.containsKey(row.parentId) && !isAbove(live, row.id, row.parentId) ? row.parentId : null;
    }

    @Override
    public boolean placeNotebook(String notebookId, String parentId, String beforeSiblingId) {
        synchronized (lock) {
            LinkedHashMap<String, NotebookEntity> live = liveById();
            NotebookEntity row = live.get(notebookId);
            if (row == null || (parentId != null && !live.containsKey(parentId))) {
                return false;
            }
            // The one slot the menu never offers: parentId shown below this notebook.
            for (NotebookEntity up = live.get(parentId); up != null; up = live.get(shownParent(live, up))) {
                if (up.id.equals(notebookId)) {
                    return false;
                }
            }
            // The slot is read from the shown siblings without this notebook,
            // so one call does a reorder, a nest and an un-nest.
            ArrayList<NotebookEntity> siblings = new ArrayList<>();
            for (NotebookEntity each : live.values()) {
                if (Objects.equals(shownParent(live, each), parentId) && !each.id.equals(notebookId)) {
                    siblings.add(each);
                }
            }
            int at = beforeSiblingId == null ? siblings.size() : indexOfNotebook(siblings, beforeSiblingId);
            if (at < 0) {
                return false;
            }
            String left = at > 0 ? siblings.get(at - 1).position : null;
            String right = at < siblings.size() ? siblings.get(at).position : null;
            if (left != null && right != null && left.compareTo(right) >= 0) {
                return false;
            }
            // Already shown there: nothing to write. A dangling pointer is kept,
            // so the parent it names still counts when it arrives.
            if (Objects.equals(shownParent(live, row), parentId)
                    && (left == null || left.compareTo(row.position) < 0)
                    && (right == null || row.position.compareTo(right) < 0)) {
                return true;
            }
            // Stored pointers may still lead from parentId up to this notebook.
            // The shown walk above did not, so that chain passes a pointer the
            // tree rule ignores (a loop). Set it to the top level it shows at,
            // and the written row shows under parentId.
            ArrayList<NotebookEntity> writes = new ArrayList<>();
            if (isAbove(live, notebookId, parentId)) {
                NotebookEntity loop = live.get(parentId);
                while (shownParent(live, loop) != null) {
                    loop = live.get(loop.parentId);
                }
                loop.parentId = null;
                loop.updatedAt = clock.getAsLong();
                writes.add(loop);
            }
            row.parentId = parentId;
            row.position = Positions.between(left, right);
            row.updatedAt = clock.getAsLong();
            writes.add(row);
            saveNotebooksQueued(writes);
            return true;
        }
    }

    private static int indexOfNotebook(List<NotebookEntity> rows, String id) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).id.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private void seedNotebooks() {
        long now = clock.getAsLong();
        for (Notebook notebook : Notebook.values()) {
            // Includes tombstones — never resurrect a deleted seed, and never
            // rename an existing row (upgrade keeps the user's titles).
            if (dao.notebook(notebook.uuid) != null) {
                continue;
            }
            NotebookEntity row = new NotebookEntity();
            row.id = notebook.uuid;
            row.title = notebook.label;
            row.position = Positions.after(dao.lastNotebookPosition());
            row.createdAt = now;
            // Seeds lose every LWW comparison, so a rename or delete from another
            // device is never undone by a fresh install re-seeding the same id.
            row.updatedAt = 0;
            dao.upsertNotebook(row);
            // Do not queue seeds into the outbox. A fresh install used to push
            // these before pull and could overwrite never-edited server seeds
            // when base_rev matched. Cloud restore pulls first; see
            // {@link #queuePlaceholderSeedsForUpload()}.
        }
    }

    private static boolean isUntouchedSeed(NotebookEntity row) {
        if (row == null || row.updatedAt != 0L || row.rev != 0L || row.deletedAt != null) {
            return false;
        }
        for (Notebook notebook : Notebook.values()) {
            if (notebook.uuid.equals(row.id)) {
                return true;
            }
        }
        return false;
    }

    private void queueLocked(String entity, String id, String op) {
        OutboxEntry entry = new OutboxEntry();
        entry.entity = entity;
        entry.id = id;
        entry.op = op;
        lastQueuedAt = Math.max(clock.getAsLong(), lastQueuedAt + 1);
        entry.queuedAt = lastQueuedAt;
        dao.upsertOutbox(entry);
    }

    /** Upsert notebook row + outbox UPSERT + Documents index. Caller set fields. */
    private void saveNotebookQueued(NotebookEntity row) {
        saveNotebooksQueued(List.of(row));
    }

    /** One transaction for all of them: a crash finds every row written or none. */
    private void saveNotebooksQueued(List<NotebookEntity> rows) {
        db.runInTransaction(() -> {
            for (NotebookEntity row : rows) {
                dao.upsertNotebook(row);
                queueLocked(OutboxEntry.NOTEBOOK, row.id, OutboxEntry.UPSERT);
            }
        });
        scheduleIndex();
    }

    private void setRevLocked(String entity, String id, long rev) {
        if (OutboxEntry.NOTEBOOK.equals(entity)) {
            NotebookEntity row = dao.notebook(id);
            if (row != null && rev > row.rev) {
                row.rev = rev;
                dao.upsertNotebook(row);
            }
        } else if (OutboxEntry.LOG.equals(entity)) {
            NotebookLogEntity row = dao.notebookLog(id);
            if (row != null && rev > row.rev) {
                row.rev = rev;
                dao.upsertNotebookLog(row);
            }
        } else if (OutboxEntry.LINK.equals(entity)) {
            PageLinkEntity row = dao.pageLink(id);
            if (row != null && rev > row.rev) {
                row.rev = rev;
                dao.upsertPageLink(row);
            }
        } else {
            BoardEntity row = dao.board(id);
            if (row != null && rev > row.rev) {
                row.rev = rev;
                dao.upsertBoard(row);
            }
        }
    }

    private boolean pendingLocked(String entity, String id) {
        return dao.outbox(entity, id) != null;
    }

    /** Null on IO failure — quiet {@code .zdl} read for push staging. */
    private byte[] readLogQuietly(String sheetId) {
        try {
            return ink.readLog(sheetId);
        } catch (IOException e) {
            Log.e(TAG, "ink log read failed " + sheetId, e);
            return null;
        }
    }

    private void scheduleIndex() {
        if (!indexPending.compareAndSet(false, true)) {
            return;
        }
        mirrorExecutor.execute(() -> {
            indexPending.set(false);
            // Room reads are thread-safe; the index is a backup and is rebuilt after every write.
            String json = buildIndex();
            if (json != null) {
                mirror.writeIndex(json);
            }
        });
    }

    private String buildIndex() {
        try {
            JSONObject root = new JSONObject();
            root.put("schema_version", ZettelDatabase.SCHEMA_VERSION);
            // Documents mirrors Ready .zdl only (v137+); catalog matches that SoT.
            root.put("ink_format", "zdl");
            root.put("generated_at", clock.getAsLong());
            JSONArray notebooks = new JSONArray();
            for (NotebookEntity row : dao.liveNotebooks()) {
                notebooks.put(new JSONObject()
                        .put("id", row.id)
                        .put("title", row.title)
                        .put("position", row.position)
                        .put("parent_id", row.parentId == null ? JSONObject.NULL : row.parentId)
                        .put("archived", row.archived));
            }
            root.put("notebooks", notebooks);
            JSONArray logs = new JSONArray();
            for (NotebookLogEntity row : dao.liveNotebookLogs()) {
                JSONObject log = new JSONObject()
                        .put("id", row.id)
                        .put("notebook_id", row.notebookId == null ? JSONObject.NULL : row.notebookId)
                        .put("ink_hash", row.inkHash == null ? JSONObject.NULL : row.inkHash)
                        .put("ink_bytes", row.inkBytes)
                        .put("slice_height", row.sliceHeight)
                        .put("file", row.inkHash == null ? JSONObject.NULL : "ink/" + row.id + ".zdl")
                        .put("created_at", row.createdAt)
                        .put("updated_at", row.updatedAt);
                if (row.conflictOf != null) {
                    log.put("conflict_of", row.conflictOf);
                }
                logs.put(log);
            }
            root.put("logs", logs);
            JSONArray links = new JSONArray();
            for (PageLinkEntity row : dao.livePageLinks()) {
                links.put(new JSONObject()
                        .put("id", row.id)
                        .put("source_id", row.sourceId)
                        .put("target_id", row.targetId));
            }
            root.put("links", links);
            return root.toString(2);
        } catch (JSONException e) {
            Log.e(TAG, "index build failed", e);
            return null;
        }
    }

    /**
     * Drops the in-memory Ready sheet so the next {@link #ensureSheet} re-reads
     * disk. Test / reload helper — not a length SoT.
     */
    public void invalidateOpenSheet(String notebookId) {
        sheetStore.invalidate(notebookId);
    }

    /**
     * Test hook: pretend the open sheet is fully flushed even when memory was
     * rewritten shorter (as after tearMoveInsert). Used to exercise the
     * holdFlush pull guard.
     */
    InkSheetStore sheetStoreForTest() {
        return sheetStore;
    }

    public void markSheetFlushedForTest(String notebookId) {
        synchronized (lock) {
            InkSheetStore.OpenSheet open = sheetStore.get(NotebookPaper.sheetId(notebookId));
            if (open != null && open.ready && open.paper != null) {
                open.flushed = open.paper.logLength();
            }
        }
    }

    @Override
    public boolean ensureSheet(String notebookId, int pageWidth, int pageHeight) {
        if (pageWidth <= 0 || pageHeight <= 0) {
            return false;
        }
        knownPageWidth = pageWidth;
        knownPageHeight = pageHeight;
        // One path: full Ready replay only — no slices-before-strokes structure dual.
        return sheetStore.ensureSheet(notebookId, pageWidth, pageHeight);
    }

    /** Why the last {@link #ensureSheet} threw, or null; its ink was left as it is. */
    public Throwable openFailure() {
        return sheetStore.openFailure;
    }

    @Override
    public boolean isSheetEnsuring(String notebookId) {
        return sheetStore.isEnsuring(notebookId);
    }

    /** Ready slices only — no ephemeral trailing blank. */
    private List<Board> projectLocked(String notebookId, NotebookPaper paper) {
        String sheetId = NotebookPaper.sheetId(notebookId);
        ArrayList<Board> pages = new ArrayList<>();
        for (int i = 0; i < paper.sliceCount(); i++) {
            String id = paper.sliceId(i);
            Board board = cache.get(id);
            if (board == null) {
                BoardEntity row = dao.board(id);
                board = new Board(id, row == null ? clock.getAsLong() : row.createdAt);
                cache.put(id, board);
            }
            board.paper = paper;
            board.sheetId = sheetId;
            board.sliceIndex = i;
            board.paperOrigin = paper.origin(i);
            board.slicePx = paper.heightAt(i);
            board.strokes.clear();
            pages.add(board);
        }
        return pages;
    }

    private void mirrorLog(String sheetId) {
        if (mirror == InkMirror.NONE) {
            return;
        }
        mirrorExecutor.execute(() -> {
            try {
                byte[] bytes = ink.readLog(sheetId);
                if (bytes != null) {
                    mirror.writeLog(sheetId, bytes);
                }
            } catch (IOException e) {
                Log.w(TAG, "mirror read failed " + sheetId, e);
            }
        });
    }

    private static final class PullFailed extends RuntimeException {
        PullFailed(IOException cause) {
            super(cause);
        }
    }

    /** Deferred wipe or delete: disk stays pre-tear until commit; Undo restores {@link #before}. */
    private static final class PendingDelete {
        final String pageId;
        final InkSheetStore.OpenSheet sheet;
        final NotebookPaper paper;
        final NotebookPaper.State before;
        final boolean wipe;

        PendingDelete(String pageId, InkSheetStore.OpenSheet sheet, NotebookPaper.State before,
                      boolean wipe) {
            this.pageId = pageId;
            this.sheet = sheet;
            this.paper = sheet.paper;
            this.before = before;
            this.wipe = wipe;
        }
    }

    // endregion
}
