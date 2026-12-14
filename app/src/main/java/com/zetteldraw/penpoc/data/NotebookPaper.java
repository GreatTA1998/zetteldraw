package com.zetteldraw.penpoc.data;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.StrokePoints;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One notebook's paper. A stroke is points on that paper: y starts at the top
 * and runs down, and the stroke has an id and no page. Pages are slices.
 * The dashed line is a mark at a slice edge. It does not cut a stroke.
 *
 * <p>The file is an append-only log. Pen-up, erase and lasso append a record.
 * They do not rewrite earlier bytes. The only cut is {@link #tear}.
 */
public final class NotebookPaper {
    public static final String SCRATCHPAD_ID = UUID.nameUUIDFromBytes(
            "zetteldraw:sheet:scratchpad".getBytes(StandardCharsets.UTF_8)).toString();
    /** Go 7 width — default {@link #pageWidth} for v1 logs. */
    public static final int PAGE_WIDTH = 1264;
    /**
     * Paint/layout ceiling for one slice. Corrupt Move/open tails have used
     * multi‑tens‑of‑millions heights that OOM {@code Bitmap.createBitmap} on open.
     */
    public static final int MAX_SLICE_HEIGHT = 32_768;

    private static final byte[] MAGIC = {'Z', 'D', 'L'};
    private static final int VERSION_LEGACY = 1; // sliceHeight + slices
    private static final int VERSION = 2; // pageWidth + sliceHeight + slices
    private static final int OP_APPEND = 1;
    private static final int OP_DELETE = 2;
    private static final int OP_TRANSLATE = 3;
    private static final int OP_TEAR = 4;
    private static final int OP_EXTEND = 5;
    private static final int TEAR_DELETE = 1;
    private static final int TEAR_WIPE = 2;

    /** Creating-device drawing width; stroke x is in {@code [0, pageWidth)}. */
    public final int pageWidth;
    /** Height of every slice added after migration-measured ones. Frozen. */
    public final int sliceHeight;
    private final ArrayList<Integer> heights = new ArrayList<>();
    private final ArrayList<String> sliceIds = new ArrayList<>();
    private final ArrayList<InkRenderer.InkStroke> strokes = new ArrayList<>();
    /**
     * Log bytes from {@link #logBase} to the end. Bytes before {@code logBase}
     * are on disk only ({@link #releaseLog}); the paper is the same either way.
     */
    private byte[] log;
    private int logBase;
    /** SHA-256 over the whole log, kept current on append; null until first asked. */
    private MessageDigest digest;
    /**
     * Highest slice that holds ink, or -1. Updated while the log is applied
     * and when a stroke moves, so opening a notebook does not walk the pages.
     */
    private int lastInked = -1;
    /** Open restored parked ink or repaired slices into this paper; the open screen says so once. */
    public boolean healedOnOpen;

    private NotebookPaper(int pageWidth, int sliceHeight, byte[] log) {
        if (pageWidth <= 0) {
            throw new IllegalArgumentException("page width " + pageWidth);
        }
        if (sliceHeight <= 0) {
            throw new IllegalArgumentException("slice height " + sliceHeight);
        }
        this.pageWidth = pageWidth;
        this.sliceHeight = sliceHeight;
        this.log = log;
    }

    public static String sheetId(String notebookId) {
        return notebookId == null ? SCRATCHPAD_ID : notebookId;
    }

    /** New notebook at the Go 7 legacy width. */
    public static NotebookPaper empty(int sliceHeight) {
        return empty(PAGE_WIDTH, sliceHeight);
    }

    /** New notebook at the creating device's page size. */
    public static NotebookPaper empty(int pageWidth, int sliceHeight) {
        NotebookPaper paper = new NotebookPaper(pageWidth, sliceHeight, new byte[0]);
        paper.log = paper.headerBytes();
        return paper;
    }

    /** Full Ready replay — strokes + structure. Only open path. */
    public static NotebookPaper replay(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 12
                || bytes[0] != MAGIC[0] || bytes[1] != MAGIC[1] || bytes[2] != MAGIC[2]) {
            throw new IOException("not a notebook ink log");
        }
        int version = bytes[3] & 0xff;
        if (version != VERSION && version != VERSION_LEGACY) {
            throw new IOException("unsupported notebook log " + version);
        }
        try {
            ByteBuffer in = ByteBuffer.wrap(bytes);
            in.position(4);
            int pageWidth = PAGE_WIDTH;
            if (version == VERSION) {
                pageWidth = in.getInt();
                if (pageWidth <= 0) {
                    throw new IOException("bad page width " + pageWidth);
                }
            }
            int sliceHeight = in.getInt();
            int sliceCount = in.getInt();
            if (sliceCount < 0 || sliceCount > 100_000) {
                throw new IOException("bad slice count " + sliceCount);
            }
            NotebookPaper paper = new NotebookPaper(pageWidth, sliceHeight, bytes);
            for (int i = 0; i < sliceCount; i++) {
                int height = in.getInt();
                if (height <= 0) {
                    throw new IOException("bad slice height");
                }
                paper.heights.add(height);
                paper.sliceIds.add(readId(in));
            }
            int good = in.position();
            while (in.remaining() > 0) {
                if (in.remaining() < 5) {
                    // A crash mid-append leaves a short tail. Earlier records stay whole.
                    break;
                }
                int op = in.get() & 0xff;
                int len = in.getInt();
                if (len < 0 || len > in.remaining()) {
                    break;
                }
                int start = in.position();
                try {
                    paper.applyOp(op, ByteBuffer.wrap(bytes, start, len));
                } catch (IOException | BufferUnderflowException | NegativeArraySizeException e) {
                    // Heal-in-place: keep the good prefix, drop this op and the rest.
                    // Do not fail the whole notebook — hundreds of pages may already be Ready.
                    break;
                }
                in.position(start + len);
                good = in.position();
            }
            // Whole log replayed: keep the caller's array (never edited in place) — a
            // Scratchpad-sized copy is what pushes a cold open toward OOM.
            paper.log = good == bytes.length ? bytes : Arrays.copyOf(bytes, good);
            return paper;
        } catch (BufferUnderflowException e) {
            // Header itself is unreadable — caller may quarantine + empty Ready.
            throw new IOException("corrupt notebook ink log", e);
        }
    }

    /**
     * Open-boundary heal: clamp absurd slice heights (paint/Bitmap killers),
     * drop empty/duplicate slice ids. Returns human labels for the launch log;
     * rewrites a compacted log when anything changed. Never deletes the
     * caller's on-disk bytes — caller may quarantine a copy first.
     */
    public ArrayList<String> healDamagedSlices() {
        ArrayList<String> notes = new ArrayList<>();
        ArrayList<Integer> keepH = new ArrayList<>(heights.size());
        ArrayList<String> keepIds = new ArrayList<>(heights.size());
        for (int i = 0; i < heights.size(); i++) {
            String id = sliceIds.get(i);
            int height = heights.get(i);
            if (id == null || id.isEmpty() || keepIds.contains(id)) {
                notes.add("quarantined-page:" + (id == null || id.isEmpty() ? ("index-" + i) : id)
                        + " (duplicate-or-empty-id)");
                continue;
            }
            if (height <= 0 || height > MAX_SLICE_HEIGHT) {
                // Corrupt Move tails used multi‑tens‑of‑millions; clamp to the
                // notebook's normal page height (capped), never to MAX alone —
                // MAX (32k) still OOMs one ARGB slice bitmap on Boox open.
                height = Math.max(1, Math.min(sliceHeight, MAX_SLICE_HEIGHT));
                notes.add("clamped-page:" + id + " height " + heights.get(i) + "→" + height);
            }
            keepH.add(height);
            keepIds.add(id);
        }
        if (notes.isEmpty()) {
            return notes;
        }
        // A stroke rides with the page of its first point, so later pages keep their
        // ink and a dropped duplicate's ink lands on the kept page with that id.
        ArrayList<InkRenderer.InkStroke> kept = new ArrayList<>(strokes.size());
        for (InkRenderer.InkStroke stroke : strokes) {
            int was = stroke.points.isEmpty() ? -1 : sliceIndexAt(stroke.yAt(0));
            int now = was < 0 ? -1 : keepIds.indexOf(sliceIds.get(was));
            if (now >= 0) {
                float top = 0f;
                for (int i = 0; i < now; i++) {
                    top += keepH.get(i);
                }
                float shift = top - origin(was);
                kept.add(shift == 0f ? stroke : shiftY(stroke, shift));
            }
        }
        strokes.clear();
        strokes.addAll(kept);
        heights.clear();
        heights.addAll(keepH);
        sliceIds.clear();
        sliceIds.addAll(keepIds);
        rewriteLogCompacted();
        refreshLastInked();
        return notes;
    }

    /** Defensive copy of the whole log. Only while no prefix was released to disk. */
    public byte[] bytes() {
        return Arrays.copyOf(logBytes(), log.length);
    }

    /** Whole-log alias (do not mutate). Only while no prefix was released to disk. */
    byte[] logBytes() {
        if (logBase != 0) {
            throw new IllegalStateException("log prefix is on disk");
        }
        return log;
    }

    /** Length of the prefix released to disk; {@link #logTail} starts no earlier. */
    int logReleased() {
        return logBase;
    }

    /** Log bytes from {@code from} to the end. {@code from} must not be before the released prefix. */
    byte[] logTail(int from) {
        if (from < logBase || from > logLength()) {
            throw new IllegalStateException("log tail " + from + " outside held " + logBase + ".." + logLength());
        }
        return Arrays.copyOfRange(log, from - logBase, log.length);
    }

    /**
     * The first {@code persisted} bytes are durable on disk: stop holding them.
     * Only {@link #logLength}, {@link #logSha256} and the unpersisted tail stay.
     */
    void releaseLog(int persisted) {
        if (persisted <= logBase || persisted > logLength()) {
            return;
        }
        digest();
        log = Arrays.copyOfRange(log, persisted - logBase, log.length);
        logBase = persisted;
    }

    private MessageDigest digest() {
        if (digest == null) {
            if (logBase != 0) {
                throw new IllegalStateException("log digest lost with released prefix");
            }
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            digest.update(log);
        }
        return digest;
    }

    private static MessageDigest copyOf(MessageDigest digest) {
        try {
            return digest == null ? null : (MessageDigest) digest.clone();
        } catch (CloneNotSupportedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Slice count from the .zdl header only (no stroke replay). 0 when missing
     * or unreadable — for restore-complete summaries without OOM risk.
     */
    public static int peekSliceCount(File log) {
        if (log == null || !log.isFile() || log.length() < 12) {
            return 0;
        }
        byte[] head = new byte[16];
        try (InputStream in = new FileInputStream(log)) {
            int n = in.read(head);
            if (n < 12 || head[0] != MAGIC[0] || head[1] != MAGIC[1] || head[2] != MAGIC[2]) {
                return 0;
            }
            int version = head[3] & 0xff;
            ByteBuffer buf = ByteBuffer.wrap(head, 4, n - 4);
            if (version == VERSION) {
                if (buf.remaining() < 12) {
                    return 0;
                }
                buf.getInt(); // pageWidth
            } else if (version != VERSION_LEGACY) {
                return 0;
            }
            if (buf.remaining() < 8) {
                return 0;
            }
            buf.getInt(); // sliceHeight
            int sliceCount = buf.getInt();
            return sliceCount < 0 || sliceCount > 100_000 ? 0 : sliceCount;
        } catch (IOException e) {
            return 0;
        }
    }

    public int sliceCount() {
        return heights.size();
    }

    /** Highest slice index that holds ink, or -1 when the sheet is blank. O(1). */
    public int lastInkedSlice() {
        return lastInked;
    }

    public int heightAt(int index) {
        return heights.get(index);
    }

    public String sliceId(int index) {
        return sliceIds.get(index);
    }

    /**
     * Index of the slice with this id, or -1. Prefer this over a cached
     * {@code Board.sliceIndex}: after delete/reorder that field can point at
     * a neighbor, and Move would tear the wrong page.
     */
    public int indexOfSliceId(String id) {
        if (id == null) {
            return -1;
        }
        for (int i = 0; i < sliceIds.size(); i++) {
            if (id.equals(sliceIds.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Stable fingerprint of every stroke id currently on this paper. */
    public Set<String> strokeIdSet() {
        HashSet<String> ids = new HashSet<>(strokes.size() * 2);
        for (InkRenderer.InkStroke stroke : strokes) {
            if (stroke != null && stroke.id != null) {
                ids.add(stroke.id);
            }
        }
        return ids;
    }

    public float origin(int index) {
        float y = 0f;
        int n = Math.min(Math.max(index, 0), heights.size());
        for (int i = 0; i < n; i++) {
            y += heights.get(i);
        }
        return y;
    }

    public List<InkRenderer.InkStroke> strokes() {
        return strokes;
    }

    public InkRenderer.InkStroke stroke(String id) {
        int index = indexOf(id);
        return index < 0 ? null : strokes.get(index);
    }

    /**
     * True when a point of some stroke lies on this slice. The pad around a
     * stroke's bounds is for drawing and hit-testing; it is not ink.
     */
    public boolean containsInk(int slice) {
        if (slice < 0 || slice >= heights.size()) {
            return false;
        }
        float top = origin(slice);
        float bottom = top + heights.get(slice);
        for (InkRenderer.InkStroke stroke : strokes) {
            if (stroke.bounds == null || stroke.bounds.bottom < top || stroke.bounds.top >= bottom) {
                continue;
            }
            for (int i = 0; i < stroke.pointCount(); i++) {
                float y = stroke.yAt(i);
                if (y >= top && y < bottom) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Strokes whose bounds meet this slice. The same object, not a copy. */
    public List<InkRenderer.InkStroke> touching(int slice) {
        ArrayList<InkRenderer.InkStroke> hit = new ArrayList<>();
        if (slice < 0 || slice >= heights.size()) {
            return hit;
        }
        float top = origin(slice);
        float bottom = top + heights.get(slice);
        for (InkRenderer.InkStroke stroke : strokes) {
            if (stroke.bounds.bottom >= top && stroke.bounds.top < bottom) {
                hit.add(stroke);
            }
        }
        return hit;
    }

    /**
     * The slice that holds the lowest point. A point on a mark belongs to the
     * slice that starts there, the same rule as {@link #sliceIndexAt}. The pad
     * around the bounds is not a point, so it does not mark the next slice.
     */
    private void noteStroke(InkRenderer.InkStroke stroke) {
        if (stroke == null || stroke.points == null || stroke.points.isEmpty() || heights.isEmpty()) {
            return;
        }
        float y = maxY(stroke);
        if (y < 0f) {
            return;
        }
        int index = sliceIndexAt(y);
        if (index < 0) {
            return;
        }
        if (index > lastInked) {
            lastInked = index;
        }
    }

    private void refreshLastInked() {
        lastInked = -1;
        for (InkRenderer.InkStroke stroke : strokes) {
            noteStroke(stroke);
        }
    }

    public int sliceIndexAt(float paperY) {
        if (paperY < 0f || heights.isEmpty()) {
            return -1;
        }
        float y = 0f;
        for (int i = 0; i < heights.size(); i++) {
            float next = y + heights.get(i);
            if (paperY < next) {
                return i;
            }
            y = next;
        }
        // Past the last real slice — no soft trailing page geometry.
        return heights.size() - 1;
    }

    /**
     * Pen-up. One stroke, however many slices it crosses. Widths stay as measured.
     * Does not grow new slices — pages are created only via {@link #appendBlankPage}.
     */
    public void appendStroke(InkRenderer.InkStroke stroke) {
        if (stroke == null || stroke.points.isEmpty()) {
            return;
        }
        strokes.add(stroke);
        noteStroke(stroke);
        append(record(OP_APPEND, strokePayload(stroke)));
    }

    /** Eraser: the whole stroke, on every slice it crosses. */
    public void deleteIds(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        ArrayList<String> gone = new ArrayList<>();
        HashSet<String> want = new HashSet<>(ids);
        strokes.removeIf(stroke -> {
            if (want.contains(stroke.id)) {
                gone.add(stroke.id);
                return true;
            }
            return false;
        });
        if (!gone.isEmpty()) {
            append(record(OP_DELETE, idsPayload(gone)));
            refreshLastInked();
        }
    }

    /**
     * Lasso release. One shift for every selected stroke, ids unchanged.
     * Undo is {@code translate(ids, -dx, -dy)}. Does not grow new slices.
     */
    public void translate(Collection<String> ids, float dx, float dy) {
        if (ids == null || ids.isEmpty() || (dx == 0f && dy == 0f)) {
            return;
        }
        HashSet<String> want = new HashSet<>(ids);
        boolean any = false;
        for (InkRenderer.InkStroke stroke : strokes) {
            if (want.contains(stroke.id)) {
                any = true;
                break;
            }
        }
        if (!any) {
            return;
        }
        ArrayList<String> moved = new ArrayList<>();
        for (int i = 0; i < strokes.size(); i++) {
            InkRenderer.InkStroke stroke = strokes.get(i);
            if (want.contains(stroke.id)) {
                strokes.set(i, stroke.translated(dx, dy));
                moved.add(stroke.id);
            }
        }
        if (!moved.isEmpty()) {
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            try {
                DataOutputStream out = new DataOutputStream(raw);
                writeIds(out, moved);
                out.writeFloat(dx);
                out.writeFloat(dy);
                out.flush();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            append(record(OP_TRANSLATE, raw.toByteArray()));
            refreshLastInked();
        }
    }

    /**
     * Explicit new page (Create new page). Appends one empty slice at frozen
     * {@link #sliceHeight}; returns its id. Never used for pen-up / soft tails.
     */
    public String appendBlankPage() {
        return appendBlankPage(UUID.randomUUID().toString());
    }

    /** Same as {@link #appendBlankPage()} with a caller-chosen id (tests / migrate). */
    public String appendBlankPage(String id) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("slice id");
        }
        extend(id, sliceHeight);
        return id;
    }

    public Tear tearDelete(int slice) {
        return tear(slice, TEAR_DELETE);
    }

    public Tear tearWipe(int slice) {
        return tear(slice, TEAR_WIPE);
    }

    /**
     * Everything a mutation can change, captured by reference: strokes and the
     * log are never edited in place, so this is a few list copies, not the ink.
     * {@link #restore} is the page-delete Undo and the failed-Move rollback.
     */
    public static final class State {
        private final ArrayList<Integer> heights;
        private final ArrayList<String> sliceIds;
        private final ArrayList<InkRenderer.InkStroke> strokes;
        private final byte[] log;
        private final int logBase;
        private final MessageDigest digest;
        private final int lastInked;

        private State(NotebookPaper paper) {
            heights = new ArrayList<>(paper.heights);
            sliceIds = new ArrayList<>(paper.sliceIds);
            strokes = new ArrayList<>(paper.strokes);
            log = paper.log;
            logBase = paper.logBase;
            digest = paper.digest;
            lastInked = paper.lastInked;
        }
    }

    public State snapshot() {
        return new State(this);
    }

    public void restore(State state) {
        heights.clear();
        heights.addAll(state.heights);
        sliceIds.clear();
        sliceIds.addAll(state.sliceIds);
        strokes.clear();
        strokes.addAll(state.strokes);
        log = state.log;
        logBase = state.logBase;
        digest = state.digest;
        lastInked = state.lastInked;
    }

    /**
     * Same-notebook reorder must not drop a page or a stroke id. Empty
     * trailing slices are real pages (Create new page) and must stay.
     *
     * <p>Used by same-paper {@link #tearMoveInsert} (Reorder / place-before spine).
     * Not on the undo stack — history is stroke edits, not slice order.
     */
    private void assertReorderPreserved(int slicesBefore, Set<String> strokeIdsBefore,
                                        String movedId) {
        if (indexOfSliceId(movedId) < 0) {
            throw new IllegalStateException("reorder dropped moved page " + movedId);
        }
        Set<String> after = strokeIdSet();
        if (!after.containsAll(strokeIdsBefore)) {
            HashSet<String> missing = new HashSet<>(strokeIdsBefore);
            missing.removeAll(after);
            throw new IllegalStateException("reorder dropped strokes " + missing);
        }
        if (heights.size() != slicesBefore) {
            throw new IllegalStateException("reorder changed slice count unexpectedly");
        }
    }

    /** Stream compacted form (header + live APPENDs) — one encode path. */
    public void writeCompacted(OutputStream out) throws IOException {
        out.write(headerBytes());
        for (InkRenderer.InkStroke stroke : strokes) {
            out.write(record(OP_APPEND, strokePayload(stroke)));
        }
        out.flush();
    }

    /** Drop fat history so it can GC before a compacted rewrite. */
    void releaseHistory() {
        setLog(headerBytes());
    }

    private void setLog(byte[] bytes) {
        log = bytes;
        logBase = 0;
        digest = null;
    }

    /** Structural Compact snapshot: shared strokes, header-only log (no fat copy). */
    NotebookPaper snapshotForCompact() {
        NotebookPaper copy = new NotebookPaper(pageWidth, sliceHeight, headerBytes());
        copy.heights.addAll(heights);
        copy.sliceIds.addAll(sliceIds);
        copy.strokes.addAll(strokes);
        copy.lastInked = lastInked;
        return copy;
    }

    /** Rewrite {@code log} as compacted; drops fat first so both never share the heap. */
    private void rewriteLogCompacted() {
        releaseHistory();
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            writeCompacted(raw);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        setLog(raw.toByteArray());
    }

    /**
     * Point this paper at a log that replays to its current ink. Strokes and
     * slices are untouched; only the history bytes change. The caller
     * ({@link InkSheetStore}) proved equivalence and swapped the disk file.
     */
    void adoptLog(byte[] equivalentLog) {
        setLog(equivalentLog);
    }

    /** True when the log is exactly {@code length} bytes hashing to {@code sha256} — without copying it. */
    boolean logIs(int length, String sha256) {
        return logLength() == length && logSha256().equals(sha256);
    }

    /**
     * The one hash of a pulled log: true when {@code bytes} are what {@code sha256} names.
     * When replay kept the caller's array, this is the paper's own running digest, so
     * {@link #releaseLog} and {@link #logSha256} reuse it. A healed paper (torn tail) holds a
     * shorter copy, so the bytes that will be written are hashed instead.
     */
    boolean acceptsHash(byte[] bytes, String sha256) {
        return (logBase == 0 && log == bytes ? logSha256() : InkFileStore.sha256(bytes)).equals(sha256);
    }

    int logLength() {
        return logBase + log.length;
    }

    String logSha256() {
        return InkFileStore.toHex(copyOf(digest()).digest());
    }

    /** Insert an empty slice at {@code index} and shift ink at/below it down. */
    private void openGap(int index, int height, String id) {
        if (index < heights.size()) {
            shiftStrokesFrom(origin(index) - 0.01f, height);
        }
        heights.add(index, height);
        sliceIds.add(index, id);
    }

    /**
     * After a cut: open the gap and drop taken strokes shifted from
     * {@code oldOrigin}. One place spine for cross Move and same-nb Reorder.
     */
    private void installTaken(int insertAt, int height, String id, float oldOrigin, Tear cut) {
        openGap(insertAt, height, id);
        float shift = origin(insertAt) - oldOrigin;
        for (InkRenderer.InkStroke piece : cut.taken) {
            InkRenderer.InkStroke moved = shiftY(piece, shift);
            strokes.add(moved);
            noteStroke(moved);
        }
        rewriteLogCompacted();
        refreshLastInked();
    }

    /**
     * Tear {@code slice} out of this paper and insert it on
     * {@code destination} immediately after {@code afterSlice}.
     * {@code afterSlice == -1} inserts at the top (empty destination).
     * Keeps the source slice id so the page identity survives the move.
     * Same {@code destination} as {@code this} reorders in place (no undo tear).
     *
     * <p>Atomic for dense pages: destination is rewritten in one pass; on
     * failure both papers are left unchanged. This is the only cross-paper
     * Move primitive ({@link #tearMoveBefore} shares {@link #tearMoveInsert}).
     */
    public Tear tearMoveAfter(int slice, NotebookPaper destination, int afterSlice) {
        return tearMoveInsert(slice, destination, afterSlice + 1);
    }

    /**
     * Tear {@code slice} out of this paper and insert it on
     * {@code destination} immediately before {@code beforeSlice}.
     * {@code beforeSlice == 0} makes it the new first page.
     * Keeps the source slice id so the page identity survives the move.
     * Same {@code destination} as {@code this} reorders in place (no undo tear).
     * Bounds / null checks live in {@link #tearMoveInsert}.
     */
    public Tear tearMoveBefore(int slice, NotebookPaper destination, int beforeSlice) {
        return tearMoveInsert(slice, destination, beforeSlice);
    }

    /**
     * Tear {@code slice} and insert it at {@code insertAt} on {@code destination}.
     * {@code insertAt == destination.sliceCount()} appends as newest.
     *
     * <p>Same paper = in-place reorder (no undo tear; {@code insertAt} is pre-cut).
     * Cross paper = id-preserving Move. One cut → {@link #installTaken} spine.
     */
    private Tear tearMoveInsert(int slice, NotebookPaper destination, int insertAt) {
        if (destination == null) {
            throw new IllegalArgumentException("destination");
        }
        if (slice < 0 || slice >= heights.size()) {
            return new Tear();
        }
        if (insertAt < 0 || insertAt > destination.heights.size()) {
            return new Tear();
        }
        boolean same = destination == this;
        if (same) {
            // insertAt is pre-cut. Already there → no-op (no undo entry).
            if (insertAt == slice || insertAt == slice + 1) {
                return new Tear();
            }
            if (slice < insertAt) {
                insertAt--;
            }
        }
        String id = sliceIds.get(slice);
        int height = heights.get(slice);
        float oldOrigin = origin(slice);
        int slicesBefore = heights.size();
        Set<String> strokeIdsBefore = same ? strokeIdSet() : null;
        int destStrokeCountBefore = destination.strokes.size();
        int destSlicesBefore = destination.heights.size();
        // Same-paper: one snapshot is source+dest. Cross: both papers roll back whole.
        State sourceBefore = snapshot();
        State destBefore = same ? sourceBefore : destination.snapshot();
        try {
            Set<String> takenIds = new HashSet<>();
            Tear cut = cut(slice, null);
            for (InkRenderer.InkStroke piece : cut.taken) {
                if (piece != null && piece.id != null) {
                    takenIds.add(piece.id);
                }
            }
            if (same) {
                closeGap(slice);
                insertAt = Math.max(0, Math.min(insertAt, heights.size()));
                destination.installTaken(insertAt, height, id, oldOrigin, cut);
                assertReorderPreserved(slicesBefore, strokeIdsBefore, id);
                // Reorder: no OP_TEAR — history is stroke edits, not slice order.
                return new Tear();
            }
            destination.installTaken(insertAt, height, id, oldOrigin, cut);
            if (destination.indexOfSliceId(id) < 0) {
                throw new IllegalStateException("dest rewrite dropped moved page " + id);
            } else if (destination.strokes.size() < destStrokeCountBefore + takenIds.size()) {
                throw new IllegalStateException("dest rewrite shrank ink unexpectedly");
            } else if (!destination.strokeIdSet().containsAll(takenIds)) {
                throw new IllegalStateException("dest rewrite missing taken stroke ids");
            } else if (destination.heights.size() < destSlicesBefore + 1) {
                throw new IllegalStateException("dest rewrite lost a slice");
            }
            closeGap(slice);
            rememberTear(slice, TEAR_DELETE, cut);
            refreshLastInked();
            return cut;
        } catch (Throwable failed) {
            // Prefer both notebooks intact over dropping a dense page mid-move.
            restore(sourceBefore);
            destination.restore(destBefore);
            throw failed instanceof RuntimeException ? (RuntimeException) failed : new IllegalStateException(failed);
        }
    }

    private Tear tear(int slice, int kind) {
        Tear cut = cut(slice, null);
        if (kind != TEAR_WIPE) {
            closeGap(slice);
        }
        rememberTear(slice, kind, cut);
        // Wipe keeps the slice (pages under it do not move). Empty trailing
        // slices are real Create-new-page blanks — never auto-trim.
        refreshLastInked();
        return cut;
    }

    private void rememberTear(int slice, int kind, Tear cut) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(raw);
            out.writeByte(kind);
            out.writeInt(slice);
            writeIds(out, cut.newIds);
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        append(record(OP_TEAR, raw.toByteArray()));
    }

    /**
     * Cut every stroke against the slice — one geometry spine for live tear
     * and log replay. Outside pieces stay. The first outside piece in draw
     * order keeps the id. Every other piece gets a new id: minted when
     * {@code recordedNewIds} is null (live), else consumed from that list
     * (replay). This is the only place a new id is born.
     *
     * <p>Taken strokes leave the paper either way; live also fills
     * {@link Tear#taken}/{@link Tear#stayed} for Move/Reorder callers.
     */
    private Tear cut(int slice, List<String> recordedNewIds) {
        float top = origin(slice);
        float bottom = top + heights.get(slice);
        boolean live = recordedNewIds == null;
        Tear result = new Tear();
        int cursor = 0;
        ArrayList<InkRenderer.InkStroke> next = new ArrayList<>(strokes.size());
        for (InkRenderer.InkStroke stroke : strokes) {
            if (stroke.bounds.bottom < top || stroke.bounds.top >= bottom) {
                next.add(stroke);
                continue;
            }
            if (whollyInside(stroke, top, bottom)) {
                if (live) {
                    result.taken.add(stroke);
                }
                continue;
            }
            List<Piece> pieces = split(stroke, top, bottom);
            boolean keptId = false;
            for (Piece piece : pieces) {
                String id;
                if (!piece.inside && !keptId) {
                    id = stroke.id;
                    keptId = true;
                } else if (live) {
                    id = UUID.randomUUID().toString();
                    result.newIds.add(id);
                } else {
                    id = cursor < recordedNewIds.size()
                            ? recordedNewIds.get(cursor++)
                            : UUID.randomUUID().toString();
                }
                InkRenderer.InkStroke born = InkRenderer.strokeWithWidths(
                        id, piece.points, piece.widths, stroke.color);
                if (piece.inside) {
                    if (live) {
                        result.taken.add(born);
                    }
                } else {
                    next.add(born);
                    if (live) {
                        result.stayed.add(born);
                    }
                }
            }
        }
        strokes.clear();
        strokes.addAll(next);
        return result;
    }

    /** True when every point of {@code stroke} lies in {@code [top, bottom)}. */
    private static boolean whollyInside(InkRenderer.InkStroke stroke, float top, float bottom) {
        for (int i = 0; i < stroke.pointCount(); i++) {
            float y = stroke.yAt(i);
            if (y < top || y >= bottom) {
                return false;
            }
        }
        return true;
    }

    private void closeGap(int slice) {
        float height = heights.get(slice);
        shiftStrokesFrom(origin(slice) + height - 0.01f, -height);
        heights.remove(slice);
        sliceIds.remove(slice);
    }

    /** Shift every stroke that touches at/below {@code y} by {@code dy}. */
    private void shiftStrokesFrom(float y, float dy) {
        for (int i = 0; i < strokes.size(); i++) {
            InkRenderer.InkStroke stroke = strokes.get(i);
            for (int p = 0; p < stroke.pointCount(); p++) {
                if (stroke.yAt(p) >= y) {
                    strokes.set(i, shiftY(stroke, dy));
                    break;
                }
            }
        }
    }

    private void extend(String id, int height) {
        heights.add(height);
        sliceIds.add(id);
        append(record(OP_EXTEND, extendPayload(id, height)));
    }

    private static byte[] extendPayload(String id, int height) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(raw);
            writeId(out, id);
            out.writeInt(height);
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return raw.toByteArray();
    }

    /** End of an on-disk log: its length and where a page appended after its last page starts. */
    public record Tail(long length, float origin, List<String> sliceIds) {
    }

    /**
     * Streams the header and page records of {@code log}, skipping stroke
     * payloads, so memory is one page list. Null when only a full open can
     * read it: a short or damaged tail, or pages the open heal would change.
     */
    public static Tail scanTail(File log) throws IOException {
        long size = log.length();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(log), 1 << 16))) {
            byte[] head = new byte[4];
            in.readFully(head);
            int version = head[3] & 0xff;
            if (head[0] != MAGIC[0] || head[1] != MAGIC[1] || head[2] != MAGIC[2]
                    || (version != VERSION && version != VERSION_LEGACY)) {
                return null;
            }
            long at = version == VERSION ? 16 : 12;
            if (version == VERSION) {
                in.readInt();
            }
            in.readInt();
            int count = in.readInt();
            if (count < 0 || count > 100_000) {
                return null;
            }
            ArrayList<Integer> heights = new ArrayList<>();
            ArrayList<String> ids = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                heights.add(in.readInt());
                byte[] id = new byte[in.readUnsignedShort()];
                in.readFully(id);
                ids.add(new String(id, StandardCharsets.UTF_8));
                at += 6 + id.length;
            }
            while (at < size) {
                if (size - at < 5) {
                    return null;
                }
                int op = in.readUnsignedByte();
                int len = in.readInt();
                at += 5;
                if (len < 0 || len > size - at) {
                    return null;
                }
                if (op == OP_APPEND) {
                    // Same bounds readStroke checks; the points themselves are skipped.
                    int idLength = in.readUnsignedShort();
                    long points = idLength + 14L > len ? -1 : (skip(in, idLength) ? in.readInt() : -1);
                    if (points < 0 || points > (len - idLength - 14L) / STROKE_POINT_BYTES
                            || !skip(in, len - idLength - 6L)) {
                        return null;
                    }
                } else if (op >= OP_DELETE && op <= OP_EXTEND) {
                    byte[] payload = new byte[len];
                    in.readFully(payload);
                    ByteBuffer body = ByteBuffer.wrap(payload);
                    if (op == OP_EXTEND) {
                        ids.add(readId(body));
                        heights.add(body.getInt());
                    } else if (op == OP_TEAR) {
                        int kind = body.get() & 0xff;
                        int slice = body.getInt();
                        readIds(body);
                        if (kind != TEAR_WIPE && slice >= 0 && slice < heights.size()) {
                            heights.remove(slice);
                            ids.remove(slice);
                        }
                    } else if (readIds(body) != null && op == OP_TRANSLATE && body.remaining() < 8) {
                        return null;
                    }
                } else {
                    return null;
                }
                at += len;
            }
            float origin = 0f;
            for (int i = 0; i < heights.size(); i++) {
                int h = heights.get(i);
                if (h <= 0 || h > MAX_SLICE_HEIGHT || ids.get(i).isEmpty() || ids.indexOf(ids.get(i)) != i) {
                    return null;
                }
                origin += h;
            }
            return new Tail(size, origin, ids);
        } catch (java.io.EOFException | BufferUnderflowException e) {
            return null;
        }
    }

    private static boolean skip(InputStream in, long n) throws IOException {
        while (n > 0) {
            long skipped = in.skip(n);
            if (skipped <= 0) {
                return false;
            }
            n -= skipped;
        }
        return true;
    }

    /**
     * Cross-notebook Move onto the end of a notebook that is not open. Tears
     * {@code slice} here as {@link #tearMoveAfter} does and returns the
     * destination records: EXTEND for the page, then its strokes shifted to
     * {@code destOrigin}. Appended to that log they replay to the page
     * {@link #installTaken} adds at the end. On failure this paper is unchanged.
     */
    public byte[] tearMoveOntoEnd(int slice, float destOrigin) {
        if (slice < 0 || slice >= heights.size()) {
            throw new IllegalArgumentException("slice " + slice);
        }
        String id = sliceIds.get(slice);
        int height = heights.get(slice);
        float shift = destOrigin - origin(slice);
        State before = snapshot();
        try {
            Tear cut = cut(slice, null);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(record(OP_EXTEND, extendPayload(id, height)));
            for (InkRenderer.InkStroke piece : cut.taken) {
                out.write(record(OP_APPEND, strokePayload(shiftY(piece, shift))));
            }
            closeGap(slice);
            rememberTear(slice, TEAR_DELETE, cut);
            refreshLastInked();
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            restore(before);
            throw new IllegalStateException("move tear failed", e);
        }
    }

    private void applyOp(int op, ByteBuffer in) throws IOException {
        switch (op) {
            case OP_APPEND: {
                InkRenderer.InkStroke added = readStroke(in);
                strokes.add(added);
                noteStroke(added);
                break;
            }
            case OP_DELETE:
                HashSet<String> gone = new HashSet<>(readIds(in));
                strokes.removeIf(stroke -> gone.contains(stroke.id));
                refreshLastInked();
                break;
            case OP_TRANSLATE: {
                List<String> ids = readIds(in);
                float dx = in.getFloat();
                float dy = in.getFloat();
                HashSet<String> want = new HashSet<>(ids);
                for (int i = 0; i < strokes.size(); i++) {
                    if (want.contains(strokes.get(i).id)) {
                        strokes.set(i, strokes.get(i).translated(dx, dy));
                    }
                }
                refreshLastInked();
                break;
            }
            case OP_TEAR: {
                int kind = in.get() & 0xff;
                int slice = in.getInt();
                List<String> newIds = readIds(in);
                if (slice < 0 || slice >= heights.size()) {
                    break;
                }
                applyTear(slice, kind, newIds);
                refreshLastInked();
                break;
            }
            case OP_EXTEND: {
                String id = readId(in);
                int height = in.getInt();
                heights.add(height);
                sliceIds.add(id);
                break;
            }
            default:
                throw new IOException("bad log op " + op);
        }
    }

    /** Replay path: same cut geometry; new ids are the ones the original tear wrote down. */
    private void applyTear(int slice, int kind, List<String> newIds) {
        cut(slice, newIds);
        if (kind != TEAR_WIPE) {
            closeGap(slice);
        }
    }

    private static List<Piece> split(InkRenderer.InkStroke stroke, float top, float bottom) {
        int n = stroke.pointCount();
        float[] widths = stroke.widthCopy();
        ArrayList<Piece> pieces = new ArrayList<>();
        StrokePoints cur = new StrokePoints(n);
        float[] curW = new float[n];
        int curN = 0;
        // Accessors throw on a poisoned null slot, the same failure the old copy hit.
        int side = sideOf(stroke.yAt(0), top, bottom);
        cur.addRaw(stroke.xAt(0), stroke.yAt(0), stroke.pressureAt(0), stroke.sizeAt(0),
                stroke.tiltXAt(0), stroke.tiltYAt(0), stroke.timeAt(0));
        curW[curN++] = widths[0];
        for (int i = 1; i < n; i++) {
            int next = sideOf(stroke.yAt(i), top, bottom);
            if (next == side) {
                cur.addRaw(stroke.xAt(i), stroke.yAt(i), stroke.pressureAt(i), stroke.sizeAt(i),
                        stroke.tiltXAt(i), stroke.tiltYAt(i), stroke.timeAt(i));
                curW[curN++] = widths[i];
                continue;
            }
            float[] edges = edgesBetween(side, next, top, bottom);
            float prevW = widths[i - 1];
            int walk = side;
            for (float edge : edges) {
                float span = stroke.yAt(i) - stroke.yAt(i - 1);
                float t = span == 0f ? 0f : (edge - stroke.yAt(i - 1)) / span;
                Lerped at = lerp(stroke, i - 1, i, prevW, widths[i], t);
                cur.addRaw(at.point.x, at.point.y, at.point.pressure, at.point.size,
                        at.point.tiltX, at.point.tiltY, at.point.timestamp);
                curW[curN++] = at.width;
                pieces.add(finish(cur, curW, curN, walk == 0));
                cur = new StrokePoints(n);
                curW = new float[n];
                curN = 0;
                cur.addRaw(at.point.x, at.point.y, at.point.pressure, at.point.size,
                        at.point.tiltX, at.point.tiltY, at.point.timestamp);
                curW[curN++] = at.width;
                walk = walk + (next > side ? 1 : -1);
            }
            cur.addRaw(stroke.xAt(i), stroke.yAt(i), stroke.pressureAt(i), stroke.sizeAt(i),
                    stroke.tiltXAt(i), stroke.tiltYAt(i), stroke.timeAt(i));
            curW[curN++] = widths[i];
            side = next;
        }
        if (curN > 0) {
            pieces.add(finish(cur, curW, curN, side == 0));
        }
        return pieces;
    }

    /**
     * Lowest ink y. Uses the cached bounds (pad stripped) so a lasso translate
     * does not walk every point of every stroke when refreshing {@link #lastInked}.
     */
    private static float maxY(InkRenderer.InkStroke stroke) {
        if (stroke == null || stroke.bounds == null) {
            return Float.NEGATIVE_INFINITY;
        }
        return stroke.bounds.bottom - (stroke.maxWidth * 0.5f + 2f);
    }

    private static Piece finish(StrokePoints points, float[] widths, int n, boolean inside) {
        Piece piece = new Piece();
        piece.points = points;
        piece.widths = Arrays.copyOf(widths, n);
        piece.inside = inside;
        return piece;
    }

    private static int sideOf(float y, float top, float bottom) {
        if (y < top) {
            return -1;
        }
        if (y >= bottom) {
            return 1;
        }
        return 0;
    }

    /** Edges crossed going from {@code from} to {@code to}, top before bottom when descending is reversed. */
    private static float[] edgesBetween(int from, int to, float top, float bottom) {
        if (from == to) {
            return new float[0];
        }
        if (from < 0 && to > 0) {
            return new float[]{top, bottom};
        }
        if (from > 0 && to < 0) {
            return new float[]{bottom, top};
        }
        if ((from < 0 && to == 0) || (from == 0 && to < 0)) {
            return new float[]{top};
        }
        return new float[]{bottom};
    }

    private static Lerped lerp(InkRenderer.InkStroke stroke, int a, int b, float wa, float wb, float t) {
        if (t < 0f) {
            t = 0f;
        } else if (t > 1f) {
            t = 1f;
        }
        Lerped out = new Lerped();
        out.point = new TouchPoint(
                stroke.xAt(a) + (stroke.xAt(b) - stroke.xAt(a)) * t,
                stroke.yAt(a) + (stroke.yAt(b) - stroke.yAt(a)) * t,
                stroke.pressureAt(a) + (stroke.pressureAt(b) - stroke.pressureAt(a)) * t,
                stroke.sizeAt(a) + (stroke.sizeAt(b) - stroke.sizeAt(a)) * t,
                (short) Math.round(stroke.tiltXAt(a) + (stroke.tiltXAt(b) - stroke.tiltXAt(a)) * t),
                (short) Math.round(stroke.tiltYAt(a) + (stroke.tiltYAt(b) - stroke.tiltYAt(a)) * t),
                stroke.timeAt(a) + (long) ((stroke.timeAt(b) - stroke.timeAt(a)) * t));
        out.width = wa + (wb - wa) * t;
        return out;
    }

    private static InkRenderer.InkStroke shiftY(InkRenderer.InkStroke stroke, float dy) {
        return dy == 0f ? stroke : stroke.translated(0f, dy);
    }

    private int indexOf(String id) {
        for (int i = 0; i < strokes.size(); i++) {
            if (strokes.get(i).id.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private byte[] headerBytes() {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(raw);
            out.write(MAGIC);
            out.writeByte(VERSION);
            out.writeInt(pageWidth);
            out.writeInt(sliceHeight);
            out.writeInt(heights.size());
            for (int i = 0; i < heights.size(); i++) {
                out.writeInt(heights.get(i));
                writeId(out, sliceIds.get(i));
            }
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return raw.toByteArray();
    }

    private void append(byte[] record) {
        byte[] next = Arrays.copyOf(log, log.length + record.length);
        System.arraycopy(record, 0, next, log.length, record.length);
        if (digest != null) {
            digest = copyOf(digest);
            digest.update(record);
        }
        log = next;
    }

    private static byte[] record(int op, byte[] payload) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(5 + payload.length);
        try {
            DataOutputStream out = new DataOutputStream(raw);
            out.writeByte(op);
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return raw.toByteArray();
    }

    private static byte[] strokePayload(InkRenderer.InkStroke stroke) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(raw);
            writeId(out, stroke.id);
            float[] widths = stroke.widthCopy();
            out.writeInt(stroke.pointCount());
            long t0 = stroke.timeAt(0);
            out.writeLong(t0);
            for (int i = 0; i < stroke.pointCount(); i++) {
                out.writeFloat(stroke.xAt(i));
                out.writeFloat(stroke.yAt(i));
                out.writeFloat(stroke.pressureAt(i));
                out.writeFloat(stroke.sizeAt(i));
                out.writeShort(stroke.tiltXAt(i));
                out.writeShort(stroke.tiltYAt(i));
                out.writeInt((int) (stroke.timeAt(i) - t0));
                out.writeFloat(widths[i]);
            }
            // Optional trailer kept for format compat; always black (color UI removed).
            out.writeInt(android.graphics.Color.BLACK);
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return raw.toByteArray();
    }

    /** Bytes per point in the stroke payload (x,y,pressure,size,tiltX,tiltY,dt,width). */
    private static final int STROKE_POINT_BYTES = 28;

    private static InkRenderer.InkStroke readStroke(ByteBuffer in) throws IOException {
        String id = readId(in);
        if (in.remaining() < 12) {
            throw new IOException("truncated stroke");
        }
        int n = in.getInt();
        // Refuse absurd counts before allocating — corrupt len can OOM the process.
        if (n < 0 || n > in.remaining() / STROKE_POINT_BYTES) {
            throw new IOException("bad stroke point count " + n);
        }
        long t0 = in.getLong();
        com.zetteldraw.penpoc.StrokePoints points = new com.zetteldraw.penpoc.StrokePoints(n);
        float[] widths = new float[n];
        for (int i = 0; i < n; i++) {
            float x = in.getFloat();
            float y = in.getFloat();
            float pressure = in.getFloat();
            float size = in.getFloat();
            short tiltX = in.getShort();
            short tiltY = in.getShort();
            long t = t0 + in.getInt();
            widths[i] = in.getFloat();
            points.addRaw(x, y, pressure, size, tiltX, tiltY, t);
        }
        if (in.remaining() >= 4) {
            in.getInt(); // skip legacy ARGB trailer
        }
        return InkRenderer.strokeWithWidths(id, points, widths, android.graphics.Color.BLACK);
    }

    private static byte[] idsPayload(List<String> ids) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            DataOutputStream out = new DataOutputStream(raw);
            writeIds(out, ids);
            out.flush();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return raw.toByteArray();
    }

    private static void writeIds(DataOutputStream out, List<String> ids) throws IOException {
        out.writeInt(ids.size());
        for (String id : ids) {
            writeId(out, id);
        }
    }

    private static void writeId(DataOutputStream out, String id) throws IOException {
        byte[] bytes = id.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String readId(ByteBuffer in) throws IOException {
        if (in.remaining() < 2) {
            throw new IOException("truncated id");
        }
        int n = in.getShort() & 0xffff;
        if (n > in.remaining()) {
            throw new IOException("truncated id");
        }
        byte[] bytes = new byte[n];
        in.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static List<String> readIds(ByteBuffer in) throws IOException {
        if (in.remaining() < 4) {
            throw new IOException("truncated id list");
        }
        int n = in.getInt();
        if (n < 0 || n > 100_000) {
            throw new IOException("bad id count " + n);
        }
        ArrayList<String> ids = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ids.add(readId(in));
        }
        return ids;
    }

    /** What a tear did. {@link #newIds} is empty unless a stroke crossed the edge. */
    public static final class Tear {
        public final ArrayList<InkRenderer.InkStroke> taken = new ArrayList<>();
        public final ArrayList<InkRenderer.InkStroke> stayed = new ArrayList<>();
        public final ArrayList<String> newIds = new ArrayList<>();
    }

    private static final class Piece {
        StrokePoints points;
        float[] widths;
        boolean inside;
    }

    private static final class Lerped {
        TouchPoint point;
        float width;
    }
}
