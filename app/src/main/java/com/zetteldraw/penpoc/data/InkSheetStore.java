package com.zetteldraw.penpoc.data;

import android.util.Log;

import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.OutboxEntry;
import com.zetteldraw.penpoc.data.db.ZettelDao;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Device authority for one notebook ink log: on-disk {@code .zdl} + Ready
 * {@link OpenSheet}. Open, remote apply, length policy, and sheet disk write
 * (rewrite / flush / holdFlush / reload) live here so those paths can be
 * reasoned about without walking {@link RoomBoardRepository}.
 *
 * <p>{@link RoomBoardRepository} still owns UI board projection, Move/tear
 * orchestration, and meta sync — it holds the shared lock and implements
 * {@link Deps}. Temporary LOC rise is fine; the win is a single SoT module
 * for sheet length and disk I/O.
 *
 * @see InkLogApply
 * @see docs/ink-sot-rewrite.md
 */
public final class InkSheetStore {
    private static final String TAG = "zd-sheet";

    /** Bridge into Room / outbox / mirror owned by the repository. */
    public interface Deps {
        Object lock();

        ZettelDao dao();

        ZettelDatabase db();

        InkFileStore ink();

        LongSupplier clock();

        boolean pendingLog(String sheetId);

        void queueLogUpsert(String sheetId);

        /** Back up the on-disk log; reads the file on the mirror thread. */
        void mirrorLog(String sheetId);

        /** After remote/local paper install: point cached boards at the new paper. */
        void bindPaperToBoards(String sheetId, NotebookPaper paper);

        /** False while live writer — push-only ink (no adopt over local). */
        boolean allowRemoteInkAdopt();

        /** True only while a Hand-back claim is adopting cloud structure. */
        default boolean claimAdopt() {
            return false;
        }
    }

    /**
     * Pulled log staged outside the lock (hash-checked + replayed once).
     * Apply under lock must not replay again.
     */
    record StagedLog(byte[] bytes, NotebookPaper paper) {
    }

    /**
     * In-memory Ready (or loading) sheet. Package-visible so Move/tear in the
     * repository can call holdFlush / rewrite under the same lock.
     */
    static final class OpenSheet {
        final String sheetId;
        final String notebookId;
        NotebookPaper paper;
        int flushed;
        boolean ready;
        /** Bumped when {@link #paper} is replaced so stale rewrite/flush snapshots abort. */
        int generation;
        /**
         * When true, flush is a no-op. Set around cross-notebook tear so a queued
         * {@code saveInk} cannot persist the source tear before dest commit.
         */
        boolean holdFlush;

        OpenSheet(String sheetId, String notebookId, NotebookPaper paper, int flushed) {
            this.sheetId = sheetId;
            this.notebookId = notebookId;
            this.paper = paper;
            this.flushed = flushed;
        }
    }

    private final Deps deps;
    private final HashMap<String, OpenSheet> sheets = new HashMap<>();
    /** One in-flight ensure per sheet — joins wait; never parallel full replays. */
    private final HashMap<String, EnsureFlight> ensuring = new HashMap<>();
    /** Why the last ensure threw (OOM included), so the open screen can say why; ink untouched. */
    volatile Throwable openFailure;

    public InkSheetStore(Deps deps) {
        this.deps = deps;
    }

    /** True while this sheet's ensure is running (including joiners). */
    public boolean isEnsuring(String notebookId) {
        synchronized (deps.lock()) {
            return ensuring.containsKey(NotebookPaper.sheetId(notebookId));
        }
    }

    private static final class EnsureFlight {
        /** A Move appending onto the closed log, not an open: joiners open after it. */
        private final boolean append;
        private boolean finished;
        private boolean result;

        EnsureFlight(boolean append) {
            this.append = append;
        }

        synchronized void complete(boolean ok) {
            finished = true;
            result = ok;
            notifyAll();
        }

        synchronized boolean await() {
            while (!finished) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return result;
        }
    }

    OpenSheet get(String sheetId) {
        return sheets.get(sheetId);
    }

    Iterable<Map.Entry<String, OpenSheet>> entrySet() {
        return sheets.entrySet();
    }

    void remove(String sheetId) {
        sheets.remove(sheetId);
    }

    public boolean isSheetReady(String notebookId) {
        synchronized (deps.lock()) {
            OpenSheet sheet = sheets.get(NotebookPaper.sheetId(notebookId));
            return sheet != null && sheet.ready;
        }
    }

    public void invalidate(String notebookId) {
        synchronized (deps.lock()) {
            sheets.remove(NotebookPaper.sheetId(notebookId));
        }
    }

    /** Hold off opening a closed sheet while a Move appends to its log. */
    boolean claimClosedAppendLocked(String sheetId) {
        if (sheets.containsKey(sheetId) || ensuring.containsKey(sheetId)) {
            return false;
        }
        ensuring.put(sheetId, new EnsureFlight(true));
        return true;
    }

    void finishClosedAppend(String sheetId) {
        EnsureFlight flight;
        synchronized (deps.lock()) {
            flight = ensuring.remove(sheetId);
        }
        flight.complete(false);
    }

    /** {@link #invalidate} only when nothing of the sheet is held back from disk. */
    boolean evictIfFlushed(String notebookId) {
        synchronized (deps.lock()) {
            String sheetId = NotebookPaper.sheetId(notebookId);
            OpenSheet open = sheets.get(sheetId);
            if (open == null) {
                return !ensuring.containsKey(sheetId);
            }
            if (!open.ready || open.holdFlush || open.paper.logLength() != open.flushed) {
                return false;
            }
            invalidate(notebookId);
            return true;
        }
    }

    /**
     * Switch this notebook onto its ink log. Returns true when Ready afterward.
     * Meta heal never queues; first empty open queues. Single-flight per sheet:
     * concurrent callers join the same work (no parallel full replays).
     * Full {@link NotebookPaper#replay} only — no slices-before-strokes dual.
     */
    public boolean ensureSheet(String notebookId, int pageWidth, int pageHeight) {
        if (pageWidth <= 0 || pageHeight <= 0) {
            return false;
        }
        String sheetId = NotebookPaper.sheetId(notebookId);
        EnsureFlight mine = null;
        EnsureFlight join;
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open != null && open.ready) {
                return true;
            }
            if (notebookId != null) {
                NotebookEntity notebook = deps.dao().notebook(notebookId);
                if (notebook == null || notebook.deletedAt != null) {
                    return false;
                }
            }
            join = ensuring.get(sheetId);
            if (join == null) {
                mine = new EnsureFlight(false);
                ensuring.put(sheetId, mine);
            }
        }
        if (join != null) {
            boolean joined = join.await();
            return join.append ? ensureSheet(notebookId, pageWidth, pageHeight) : joined;
        }
        boolean ok = false;
        try {
            ok = ensureSheetBody(notebookId, sheetId, pageWidth, pageHeight);
        } finally {
            mine.complete(ok);
            synchronized (deps.lock()) {
                if (ensuring.get(sheetId) == mine) {
                    ensuring.remove(sheetId);
                }
            }
        }
        return ok;
    }

    private boolean ensureSheetBody(String notebookId, String sheetId, int pageWidth, int pageHeight) {
        openFailure = null;
        try {
            return openOrHealSheet(notebookId, sheetId, pageWidth, pageHeight);
        } catch (Throwable t) {
            // OOM and friends say nothing about the bytes: quarantining here emptied
            // healthy notebooks whenever the heap ran out. Files stay as they are.
            Log.e(TAG, "ink log open failed; ink untouched " + sheetId, t);
            LaunchLog.mark("sheet " + sheetId + " open failed, ink untouched: " + t);
            openFailure = t;
            return false;
        }
    }

    private boolean openOrHealSheet(String notebookId, String sheetId, int pageWidth, int pageHeight)
            throws IOException {
        byte[] existing;
        try {
            existing = deps.ink().readLog(sheetId);
        } catch (IOException e) {
            Log.e(TAG, "ink log unreadable " + sheetId, e);
            existing = null;
        }
        if (existing != null) {
            try {
                RoomBoardRepository.logReplays.incrementAndGet();
                NotebookPaper paper = NotebookPaper.replay(existing);
                // v234–v239 parked healthy logs on OOM and left an empty one: take them back.
                File restored = null;
                for (File parked : paper.sliceCount() == 0 ? deps.ink().quarantined(sheetId) : new File[0]) {
                    try {
                        byte[] bytes = InkFileStore.readFile(parked);
                        NotebookPaper candidate = NotebookPaper.replay(bytes);
                        if (candidate.sliceCount() > 0) {
                            existing = bytes;
                            paper = candidate;
                            restored = parked;
                            break;
                        }
                    } catch (IOException | RuntimeException stillBad) {
                        Log.w(TAG, "quarantined log stays parked " + parked.getName(), stillBad);
                    }
                }
                ArrayList<String> sliceNotes = paper.healDamagedSlices();
                paper.healedOnOpen = restored != null || !sliceNotes.isEmpty();
                // Alias when whole log replayed — no fat copy beside Ready.
                byte[] healed = paper.logBytes();
                // Prefix heal / slice heal / restore: rewrite in place so the next open is
                // clean. Never queue — do not push a truncated/healed body over cloud.
                if (paper.healedOnOpen || healed.length != existing.length) {
                    // Keep the pre-heal bytes aside when slices were clamped/dropped.
                    File preimage = sliceNotes.isEmpty() ? null : deps.ink().quarantineCopy(sheetId, existing);
                    deps.ink().writeLog(sheetId, healed);
                    LaunchLog.mark("healed ink log " + sheetId + " " + existing.length + "→" + healed.length + " bytes"
                            + (restored == null ? "" : "; restored " + paper.sliceCount() + " pages from "
                                    + restored.getName() + " (kept)")
                            + (sliceNotes.isEmpty() ? "" : "; " + String.join("; ", sliceNotes))
                            + (preimage == null ? "" : "; preimage → " + preimage.getName()));
                }
                installSheet(notebookId, sheetId, paper, healed.length, false);
                return isSheetReady(notebookId);
            } catch (IOException | RuntimeException e) {
                // Header-level corruption: quarantine the file (keep bytes on disk),
                // then empty Ready so *this* sheet opens and other notebooks stay usable.
                Log.e(TAG, "ink log will not replay " + sheetId + "; quarantining", e);
                File quarantined = deps.ink().quarantineLog(sheetId);
                LaunchLog.mark("quarantined ink log " + sheetId + " (" + e.getMessage() + ")"
                        + (quarantined == null ? "" : " → " + quarantined.getName()));
                return installEmptyReady(notebookId, pageWidth, pageHeight, false);
            }
        }
        synchronized (deps.lock()) {
            if (deps.dao().notebookLog(sheetId) != null) {
                // Meta says log-backed but file gone — open blank locally; cloud
                // blob untouched (queue=false). Hand-off only if user chooses later.
                LaunchLog.mark("ink log missing for " + sheetId + "; empty Ready heal");
                return installEmptyReady(notebookId, pageWidth, pageHeight, false);
            }
        }
        // First open of an empty notebook — Ready .zdl, queue LOG.
        return installEmptyReady(notebookId, pageWidth, pageHeight, true);
    }

    /**
     * Blank Ready sheet so UI paints. Quarantine heal / missing-file heal use
     * {@code queue=false}; first empty open uses {@code queue=true}.
     */
    private boolean installEmptyReady(String notebookId, int pageWidth, int pageHeight, boolean queue) {
        String sheetId = NotebookPaper.sheetId(notebookId);
        NotebookPaper empty = NotebookPaper.empty(pageWidth, pageHeight);
        byte[] bytes = empty.logBytes();
        try {
            deps.ink().writeLog(sheetId, bytes);
        } catch (IOException e) {
            Log.e(TAG, "empty Ready write failed " + sheetId, e);
            return false;
        }
        installSheet(notebookId, sheetId, empty, bytes.length, queue);
        return isSheetReady(notebookId);
    }

    /** {@code paper} replays the first {@code flushed} bytes on disk, which it stops holding. */
    void installSheet(String notebookId, String sheetId, NotebookPaper paper, int flushed,
                      boolean queue) {
        synchronized (deps.lock()) {
            OpenSheet open = new OpenSheet(sheetId, notebookId, paper, flushed);
            open.ready = true;
            sheets.put(sheetId, open);
            ensureNotebookLogMetaLocked(open, paper.logLength(), paper.logSha256(), queue);
            paper.releaseLog(flushed);
            if (queue) {
                deps.mirrorLog(sheetId);
            }
        }
    }

    /**
     * Apply a pulled notebook log. Caller holds {@link Deps#lock()}. All body
     * installs go through {@link InkLogApply#decide}. {@code stagedLogs} was
     * replayed once outside the lock — do not replay again here.
     */
    void applyRemoteLogLocked(NotebookLogEntity remote, Map<String, StagedLog> stagedLogs,
                              List<Runnable> mirrorOps) throws IOException {
        ZettelDao dao = deps.dao();
        NotebookLogEntity local = dao.notebookLog(remote.id);
        if (local != null && local.deletedAt != null) {
            local = null;
        }
        OpenSheet open = sheets.get(remote.id);
        if (remote.conflictOf == null
                && local == null && open != null && open.ready && open.paper != null) {
            local = ensureNotebookLogMetaLocked(open, open.paper.logLength(), open.paper.logSha256(), false);
        }

        boolean conflictCopy = remote.conflictOf != null;
        // Same omitted-blob rule as MetaPullApply boards: hash match ⇒ local body is SoT.
        boolean hasBody = !conflictCopy && remote.deletedAt == null && remote.inkHash != null;
        byte[] bytes = null;
        NotebookPaper paper = null;
        int localSlices = -1;
        int remoteSlices = -1;
        long diskBytes = 0L;
        if (conflictCopy) {
            StagedLog staged = stagedLogs.remove(remote.id);
            bytes = staged == null ? null : staged.bytes();
        } else if (hasBody) {
            StagedLog staged = stagedLogs.remove(remote.id);
            if (staged != null && staged.bytes() != null && staged.paper() != null) {
                bytes = staged.bytes();
                paper = staged.paper();
                localSlices = localReadySliceCountLocked(remote.id, open);
                diskBytes = localInkLogBytes(remote.id);
                remoteSlices = paper.sliceCount();
            } else if (local != null && remote.inkHash.equals(local.inkHash)) {
                hasBody = false;
            } else {
                throw new IOException("bad ink log for " + remote.id);
            }
        }

        boolean holdFlush = open != null && open.ready && open.holdFlush;
        boolean unflushed = open != null && open.ready && open.paper != null
                && open.paper.logLength() > open.flushed;
        InkLogApply.Decision decision = InkLogApply.decide(new InkLogApply.Facts(
                conflictCopy,
                remote.deletedAt != null,
                hasBody,
                deps.allowRemoteInkAdopt(),
                localSlices,
                remoteSlices,
                diskBytes,
                bytes == null ? 0L : bytes.length,
                local == null ? null : local.rev,
                remote.rev,
                holdFlush,
                unflushed,
                deps.pendingLog(remote.id),
                local == null ? 0L : local.updatedAt,
                remote.updatedAt,
                deps.claimAdopt()));

        switch (decision) {
            case SHELVE_CONFLICT_COPY:
                if (bytes != null) {
                    deps.ink().writeLog(remote.id, bytes);
                    mirrorOps.add(() -> deps.mirrorLog(remote.id));
                }
                upsertLogClearOutbox(remote);
                return;
            case REFUSE_SHORTER:
                LaunchLog.mark("pull refused shorter log for " + remote.id
                        + " remoteSlices=" + remoteSlices
                        + " localSlices=" + localSlices);
                shelfShorterRemoteLogLocked(remote, bytes, mirrorOps);
                ensureLocalLogQueuedLocked(remote.id, open);
                return;
            case KEEP_LIVE_LOCAL:
                LaunchLog.mark("live writer keeps local log " + remote.id
                        + " remoteSlices=" + remoteSlices
                        + " localSlices=" + localSlices
                        + " remoteBytes=" + (bytes == null ? 0 : bytes.length)
                        + " diskBytes=" + diskBytes);
                ensureLocalLogQueuedLocked(remote.id, open);
                return;
            case ADOPT_LONGER:
                LaunchLog.mark("pull adopts longer log for " + remote.id
                        + " remoteSlices=" + remoteSlices
                        + " localSlices=" + localSlices
                        + " remoteBytes=" + bytes.length
                        + " diskBytes=" + diskBytes);
                // fall through — same primary-body install as LWW_REPLACE
            case LWW_REPLACE:
                // Ready conflict shelf: pending local loser → hidden conflict_of
                // copy before primary replace (MetaPullApply.conflictCopy for .zdl).
                if (InkLogApply.shelvesLosingLocal(
                        decision,
                        deps.pendingLog(remote.id),
                        localInkHashForShelfLocked(local, open),
                        local == null ? null : local.deletedAt,
                        remote.inkHash,
                        remote.deletedAt)) {
                    shelfLosingLocalLogLocked(remote.id, local, open, mirrorOps);
                }
                installRemotePaperLocked(remote, paper, bytes, open, mirrorOps);
                upsertLogClearOutbox(remote);
                return;
            case SKIP_REV:
            case SKIP_HOLD_FLUSH:
            case SKIP_UNFLUSHED:
            case SKIP_PENDING_NEWER:
                return;
            case UPSERT_META_ONLY:
                upsertLogClearOutbox(remote);
                return;
            default:
                throw new IllegalStateException("unhandled InkLogApply decision " + decision);
        }
    }

    private void upsertLogClearOutbox(NotebookLogEntity remote) {
        deps.dao().upsertNotebookLog(remote);
        deps.dao().deleteOutbox(OutboxEntry.LOG, remote.id);
    }

    private void installRemotePaperLocked(NotebookLogEntity remote, NotebookPaper paper, byte[] bytes,
                                          OpenSheet open, List<Runnable> mirrorOps) throws IOException {
        // Disk guard: never shrink a longer local .zdl (Apply should already refuse).
        long disk = localInkLogBytes(remote.id);
        if (!deps.claimAdopt() && disk > 0 && bytes != null && bytes.length < disk) {
            throw new IOException("refused shorter .zdl write for " + remote.id
                    + " remoteBytes=" + bytes.length + " diskBytes=" + disk);
        }
        deps.ink().writeLog(remote.id, bytes);
        mirrorOps.add(() -> deps.mirrorLog(remote.id));
        // Catch-up / restore: disk is SoT. Update an already-open sheet; do not
        // pin every adopted notebook in RAM (50+ papers OOMs a 256MB Boox).
        if (deps.allowRemoteInkAdopt() && open == null) {
            return;
        }
        if (open == null) {
            open = new OpenSheet(remote.id, remote.notebookId, paper, bytes.length);
            sheets.put(remote.id, open);
        } else {
            open.paper = paper;
            open.flushed = bytes.length;
            open.generation++;
        }
        paper.releaseLog(bytes.length);
        open.ready = true;
        deps.bindPaperToBoards(remote.id, paper);
    }

    private int localReadySliceCountLocked(String sheetId, OpenSheet open) {
        if (open != null && open.ready && open.paper != null) {
            return open.paper.sliceCount();
        }
        try {
            byte[] existing = deps.ink().readLog(sheetId);
            if (existing == null || existing.length == 0) {
                return -1;
            }
            return NotebookPaper.replay(existing).sliceCount();
        } catch (IOException e) {
            Log.e(TAG, "local log slice count failed " + sheetId, e);
            return -1;
        }
    }

    /** On-disk {@code .zdl} length without loading the file (Scratchpad can be multi-MB). */
    long localInkLogBytes(String sheetId) {
        File file = sheetId == null ? null : deps.ink().logFile(sheetId);
        return file != null && file.isFile() ? file.length() : 0L;
    }

    /** Disk hash of the primary {@code .zdl}, or empty when missing/unreadable. */
    public String localInkLogHash(String sheetId) {
        File file = sheetId == null ? null : deps.ink().logFile(sheetId);
        if (file == null || !file.isFile() || file.length() == 0) {
            return "";
        }
        try {
            return InkFileStore.sha256File(file);
        } catch (IOException e) {
            Log.e(TAG, "local ink log hash failed " + sheetId, e);
            return "";
        }
    }

    /**
     * After a Move dest rewrite: disk must replay and still name {@code pageId}.
     * False → caller restores the dest preimage and does not flush the source tear.
     */
    boolean verifySheetContainsPage(String sheetId, String pageId) {
        if (sheetId == null || pageId == null) {
            return false;
        }
        try {
            byte[] bytes = deps.ink().readLog(sheetId);
            if (bytes == null || bytes.length == 0) {
                return false;
            }
            return NotebookPaper.replay(bytes).indexOfSliceId(pageId) >= 0;
        } catch (IOException | RuntimeException | Error e) {
            Log.e(TAG, "dest verify failed " + sheetId, e);
            return false;
        }
    }

    /**
     * Writer thread. Replaces the whole on-disk log (reorder / Move dest-first
     * rewrite). Resets {@code flushed} so a later append starts from the new end.
     *
     * @return false when the sheet could not be written; caller must not tear
     *     the source on disk (and should reload memory from disk).
     */
    boolean rewriteSheetOrFalse(String sheetId) {
        if (sheetId == null) {
            return false;
        }
        byte[] all;
        String hash;
        int generation;
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open == null || !open.ready) {
                return false;
            }
            try {
                all = liveLogLocked(open);
            } catch (IOException e) {
                Log.e(TAG, "ink log rewrite read failed " + sheetId, e);
                return false;
            }
            hash = open.paper.logSha256();
            generation = open.generation;
        }
        try {
            deps.ink().writeLog(sheetId, all);
        } catch (IOException e) {
            Log.e(TAG, "ink log rewrite failed " + sheetId, e);
            LaunchLog.mark("ink log rewrite failed " + sheetId + ": " + e.getMessage());
            return false;
        }
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open == null) {
                return false;
            }
            // A pull/reconcile replaced paper while we held a stale snapshot —
            // do not stamp short meta or leave the long disk overwritten without repair.
            if (open.generation != generation) {
                LaunchLog.mark("rewrite aborted; sheet generation advanced " + sheetId);
                try {
                    byte[] live = liveLogLocked(open);
                    deps.ink().writeLog(sheetId, live);
                    open.flushed = live.length;
                    open.paper.releaseLog(live.length);
                } catch (IOException e) {
                    Log.e(TAG, "rewrite repair failed " + sheetId, e);
                    return false;
                }
                return true;
            }
            open.flushed = all.length;
            // One post-write spine: meta via ensureNotebookLogMetaLocked, then mirror.
            ensureNotebookLogMetaLocked(open, all.length, hash, true);
            open.paper.releaseLog(all.length);
            deps.mirrorLog(sheetId);
        }
        return true;
    }

    /** Whole live log: the released prefix from disk plus the held tail. Caller holds the lock. */
    private byte[] liveLogLocked(OpenSheet open) throws IOException {
        int released = open.paper.logReleased();
        byte[] tail = open.paper.logTail(released);
        if (released == 0) {
            return tail;
        }
        byte[] disk = deps.ink().readLog(open.sheetId);
        if (disk == null || disk.length < released) {
            throw new IOException("log prefix missing on disk " + open.sheetId);
        }
        byte[] all = java.util.Arrays.copyOf(disk, released + tail.length);
        System.arraycopy(tail, 0, all, released, tail.length);
        return all;
    }

    /**
     * Identity of the log Compact read: length + sha256 (so the
     * re-check copies nothing), the paper generation, and whether it was the
     * open Ready paper or the disk file. {@link #swapCompactedLog} refuses
     * unless the live log is still exactly this.
     */
    record LogId(String notebookId, int length, String sha256, int generation, boolean open) {
    }

    /** Streamed Compact sidecar + live-log identity. No fat/compacted {@code byte[]} retained. */
    record CompactStaging(LogId from, File staged, String sha256, int length,
                          int slices, int strokes, int lastInked) {
    }

    /**
     * Vacuum into {@code <id>.compact.tmp}. Open: in-place identity + structural
     * snapshot under the lock, stream outside. Closed: one replay, stream,
     * {@link NotebookPaper#releaseHistory}. Null when busy or missing.
     */
    CompactStaging stageCompacted(String sheetId) throws IOException {
        LogId from;
        NotebookPaper encode;
        synchronized (deps.lock()) {
            OpenSheet sheet = sheets.get(sheetId);
            if (sheet != null) {
                if (!sheet.ready || sheet.holdFlush) {
                    return null;
                }
                from = new LogId(sheet.notebookId, sheet.paper.logLength(),
                        sheet.paper.logSha256(), sheet.generation, true);
                encode = sheet.paper.snapshotForCompact();
            } else {
                from = null;
                encode = null;
            }
        }
        if (encode != null) {
            return streamSidecar(sheetId, from, encode);
        }
        byte[] bytes = deps.ink().readLog(sheetId);
        if (bytes == null) {
            return null;
        }
        NotebookLogEntity row = deps.dao().notebookLog(sheetId);
        from = new LogId(row == null ? null : row.notebookId, bytes.length,
                InkFileStore.sha256(bytes), 0, false);
        encode = NotebookPaper.replay(bytes);
        if (!encode.logIs(from.length(), from.sha256())) {
            throw new IOException("log has a damaged tail; open it once to heal, then retry");
        }
        CompactStaging staged = streamSidecar(sheetId, from, encode);
        encode.releaseHistory();
        return staged;
    }

    private CompactStaging streamSidecar(String sheetId, LogId from, NotebookPaper paper)
            throws IOException {
        InkFileStore.Staged staged = deps.ink().stageDigested(sheetId, "compact", paper::writeCompacted);
        return new CompactStaging(from, staged.file(), staged.sha256(), staged.length(),
                paper.sliceCount(), paper.strokes().size(), paper.lastInkedSlice());
    }

    /**
     * Writer thread. Rename sidecar → live when still identical to {@code from};
     * drop fat log before reading compacted so both never share the heap.
     */
    boolean swapCompactedLog(String sheetId, LogId from, File staged,
                             NotebookPaper compactedPaper) throws IOException {
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            File live = deps.ink().logFile(sheetId);
            if (from.open()) {
                if (open == null || !open.ready || open.holdFlush || open.generation != from.generation()
                        || !open.paper.logIs(from.length(), from.sha256())) {
                    return false;
                }
            } else if (open != null || live.length() != from.length()
                    || !InkFileStore.sha256File(live).equals(from.sha256())) {
                return false;
            }
            deps.ink().commitTo(staged, live);
            if (open != null) {
                open.paper.releaseHistory();
            }
            byte[] compacted = deps.ink().readLog(sheetId);
            if (compacted == null) {
                throw new IOException("compacted log missing after rename " + sheetId);
            }
            if (open != null) {
                open.paper.adoptLog(compacted);
                open.flushed = compacted.length;
                open.generation++;
            } else {
                compactedPaper.adoptLog(compacted);
                open = new OpenSheet(sheetId, from.notebookId(), compactedPaper, compacted.length);
            }
            ensureNotebookLogMetaLocked(open, compacted.length, open.paper.logSha256(), true);
            open.paper.releaseLog(compacted.length);
            deps.mirrorLog(sheetId);
            return true;
        }
    }

    /**
     * Hold or release flush for one sheet. Place/Move holds both sheets until
     * dest-first persist finishes (or reloads from disk on failure).
     */
    void setSheetFlushHeld(String sheetId, boolean held) {
        if (sheetId == null) {
            return;
        }
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open != null) {
                open.holdFlush = held;
            }
        }
    }

    /** Same hold bit for source + dest (place/Move pair). */
    void setPairFlushHeld(String sourceSheetId, String destSheetId, boolean held) {
        setSheetFlushHeld(sourceSheetId, held);
        setSheetFlushHeld(destSheetId, held);
    }

    /** Writer thread. Appends the new tail of the log. False when append was needed and failed. */
    boolean flushSheetOrFalse(String sheetId) {
        if (sheetId == null) {
            return false;
        }
        byte[] suffix;
        String hash;
        int flushed;
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open == null || !open.ready) {
                return false;
            }
            if (open.holdFlush) {
                // Cross-notebook place/move is in flight: do not append a torn
                // source (or a rewritten dest suffix) ahead of dest-first persist.
                return true;
            }
            flushed = open.paper.logLength();
            if (flushed <= open.flushed) {
                return true;
            }
            suffix = open.paper.logTail(open.flushed);
            hash = open.paper.logSha256();
        }
        try {
            deps.ink().appendLog(sheetId, suffix);
        } catch (IOException e) {
            Log.e(TAG, "ink log append failed " + sheetId, e);
            LaunchLog.mark("ink log append failed " + sheetId + ": " + e.getMessage());
            return false;
        }
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open == null) {
                return false;
            }
            open.flushed = Math.max(open.flushed, flushed);
            open.paper.releaseLog(open.flushed);
            NotebookLogEntity row = deps.dao().notebookLog(sheetId);
            // Append already on disk; skip Room/outbox/mirror when meta already matches.
            if (row != null && java.util.Objects.equals(row.inkHash, hash)) {
                return true;
            }
            ensureNotebookLogMetaLocked(open, flushed, hash, true);
            deps.mirrorLog(sheetId);
        }
        return true;
    }

    /**
     * Replace an open sheet's in-memory paper with the on-disk log. Used when a
     * cross-notebook dest write fails after an in-memory tear: disk still has
     * the page on the source, so prefer that over a stuck holdFlush.
     */
    void reloadSheetFromDisk(String sheetId, int fallbackSliceHeight) {
        if (sheetId == null) {
            return;
        }
        byte[] existing;
        try {
            existing = deps.ink().readLog(sheetId);
        } catch (IOException e) {
            Log.e(TAG, "reload sheet failed " + sheetId, e);
            return;
        }
        synchronized (deps.lock()) {
            OpenSheet open = sheets.get(sheetId);
            if (open == null) {
                return;
            }
            try {
                if (existing == null || existing.length == 0) {
                    int width = open.paper != null && open.paper.pageWidth > 0
                            ? open.paper.pageWidth : NotebookPaper.PAGE_WIDTH;
                    int height = open.paper != null && open.paper.sliceHeight > 0
                            ? open.paper.sliceHeight : Math.max(1, fallbackSliceHeight);
                    open.paper = NotebookPaper.empty(width, height);
                    open.flushed = open.paper.logLength();
                } else {
                    open.paper = NotebookPaper.replay(existing);
                    open.flushed = existing.length;
                    open.paper.releaseLog(existing.length);
                }
            } catch (IOException e) {
                Log.e(TAG, "reload sheet replay failed " + sheetId, e);
            }
        }
    }

    private void shelfShorterRemoteLogLocked(NotebookLogEntity remote, byte[] remoteBytes,
                                            List<Runnable> mirrorOps) throws IOException {
        NotebookLogEntity copy = remote.copy();
        copy.id = UUID.randomUUID().toString();
        copy.conflictOf = remote.id;
        copy.rev = 0;
        copy.deletedAt = null;
        deps.ink().writeLog(copy.id, remoteBytes);
        String id = copy.id;
        mirrorOps.add(() -> deps.mirrorLog(id));
        deps.dao().upsertNotebookLog(copy);
        deps.queueLogUpsert(copy.id);
    }

    /**
     * Exception shelf for Ready: keep the losing local primary {@code .zdl} as a
     * hidden {@code conflict_of} copy before remote replaces the primary. Mirrors
     * {@link MetaPullApply}'s board {@code conflictCopy} so Hand-off / history
     * races do not drop ink once writers are Ready-only.
     */
    private void shelfLosingLocalLogLocked(String primaryId, NotebookLogEntity local,
                                           OpenSheet open, List<Runnable> mirrorOps)
            throws IOException {
        byte[] localBytes = null;
        if (open != null && open.ready && open.paper != null) {
            localBytes = liveLogLocked(open);
        }
        if (localBytes == null || localBytes.length == 0) {
            localBytes = deps.ink().readLog(primaryId);
        }
        if (localBytes == null || localBytes.length == 0) {
            return;
        }
        NotebookLogEntity copy = local != null ? local.copy() : new NotebookLogEntity();
        copy.id = UUID.randomUUID().toString();
        copy.notebookId = local != null ? local.notebookId
                : (open != null ? open.notebookId : null);
        copy.inkHash = InkFileStore.sha256(localBytes);
        copy.inkBytes = localBytes.length;
        if (open != null && open.paper != null) {
            copy.sliceHeight = open.paper.sliceHeight;
        }
        copy.conflictOf = primaryId;
        copy.rev = 0;
        copy.deletedAt = null;
        if (copy.createdAt == 0L) {
            copy.createdAt = deps.clock().getAsLong();
        }
        if (copy.updatedAt == 0L) {
            copy.updatedAt = deps.clock().getAsLong();
        }
        deps.ink().writeLog(copy.id, localBytes);
        String id = copy.id;
        mirrorOps.add(() -> deps.mirrorLog(id));
        deps.dao().upsertNotebookLog(copy);
        deps.queueLogUpsert(copy.id);
        LaunchLog.mark("shelved losing local log " + primaryId + " as " + copy.id);
    }

    /** Hash of the local primary body for {@link InkLogApply#shelvesLosingLocal}. */
    private String localInkHashForShelfLocked(NotebookLogEntity local, OpenSheet open) {
        if (local != null && local.inkHash != null) {
            return local.inkHash;
        }
        if (open != null && open.ready && open.paper != null && open.paper.logLength() > 0) {
            return open.paper.logSha256();
        }
        return null;
    }

    private void ensureLocalLogQueuedLocked(String sheetId, OpenSheet open) {
        if (open != null && open.ready && open.paper != null) {
            ensureNotebookLogMetaLocked(open, open.paper.logLength(), open.paper.logSha256(), true);
            return;
        }
        NotebookLogEntity row = deps.dao().notebookLog(sheetId);
        if (row != null && row.conflictOf == null && row.deletedAt == null) {
            deps.queueLogUpsert(sheetId);
        }
    }

    /**
     * Upserts live {@code notebook_logs} metadata. Queues only when {@code queue}
     * is true — never merely because the row is new.
     */
    NotebookLogEntity ensureNotebookLogMetaLocked(OpenSheet open, int length, String sha256, boolean queue) {
        if (open == null || open.paper == null) {
            return null;
        }
        return noteLogLocked(open.sheetId, open.notebookId, open.paper.sliceHeight, length, sha256, queue);
    }

    /** A closed notebook's log grew on disk (Move onto its end): new meta, queued. */
    void noteClosedLogLocked(String sheetId, String notebookId, int length, String sha256) {
        NotebookLogEntity row = deps.dao().notebookLog(sheetId);
        noteLogLocked(sheetId, notebookId, row == null ? 0 : row.sliceHeight, length, sha256, true);
    }

    private NotebookLogEntity noteLogLocked(String sheetId, String notebookId, int sliceHeight,
                                            int length, String sha256, boolean queue) {
        long now = deps.clock().getAsLong();
        NotebookLogEntity row = deps.dao().notebookLog(sheetId);
        if (row == null) {
            row = new NotebookLogEntity();
            row.id = sheetId;
            row.notebookId = notebookId;
            row.createdAt = now;
            row.rev = 0;
        }
        row.inkHash = sha256;
        row.inkBytes = length;
        if (sliceHeight > 0) {
            row.sliceHeight = sliceHeight;
        }
        if (queue) {
            row.updatedAt = Math.max(row.updatedAt, now);
        } else if (row.updatedAt == 0L) {
            row.updatedAt = now;
        }
        row.deletedAt = null;
        row.conflictOf = null;
        NotebookLogEntity stored = row;
        deps.db().runInTransaction(() -> {
            deps.dao().upsertNotebookLog(stored);
            if (queue) {
                deps.queueLogUpsert(stored.id);
            }
        });
        return stored;
    }
}
