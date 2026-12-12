package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.data.db.NotebookEntity;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.PageLinkEntity;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** What the sync engine needs from local storage. Transport lives in {@code sync}. */
public interface SyncStore {
    /**
     * Blobs larger than this leave the JSON Base64 path and use raw {@code /sync/blob/:hash}.
     * Keep in sync with server {@code INLINE_BLOB_MAX_BYTES} and {@code SyncProtocol}.
     */
    int INLINE_BLOB_MAX_BYTES = 256 * 1024;

    /**
     * Next outbox rows to push, with the ink blobs they reference.
     * Ready {@code .zdl} / LOG is ink push SoT.
     */
    PushBatch pendingPush(int limit);

    void applyPushResults(PushBatch batch, List<PushResult> results);

    long pullCursor();

    /** Apply one pulled page and advance the cursor, atomically. */
    void applyPull(PullPage page) throws IOException;

    /**
     * On-disk ink-log byte length for {@code sheetId}, or {@code 0} if the
     * {@code .zdl} file is missing. Must not fall back to Room meta — a stale
     * long {@code ink_bytes} row with a short/missing file would skip reconcile.
     */
    default long localInkLogBytes(String sheetId) {
        return 0L;
    }

    /**
     * Sha256 of the on-disk ink log, or empty when the file is missing.
     * Reconcile adopts when the cloud hash differs and remote bytes are not shorter.
     */
    default String localInkLogHash(String sheetId) {
        return "";
    }

    /**
     * On-disk Ready {@code .zdl} files for Prepare blob PUTs (sha256 + notebook label).
     * Labels match Compact &amp; back-up progress copy.
     */
    default List<LocalInkBlob> localInkBlobs() {
        return List.of();
    }

    /** One local Ready log Prepare will PUT (and name in the progress chip). */
    record LocalInkBlob(String hash, File file, String label) {}

    /**
     * Queue every live Ready log for upsert so Prepare can push current
     * {@code ink_hash} meta alongside blob PUTs (outbox may be empty after sync).
     *
     * @return how many new outbox rows were added
     */
    default int queueAllLiveLogsForUpload() {
        return 0;
    }

    /**
     * Ink hashes confirmed present on the sync host during this Prepare gate
     * (successful {@code PUT /sync/blob}). {@link #pendingPush} treats these as
     * meta-only so Syncing changes does not re-stream large logs one-per-batch.
     */
    default void rememberRemoteInkHash(String hash) {
    }

    default void clearRemoteInkHashes() {
    }

    default boolean isRemoteInkHashKnown(String hash) {
        return false;
    }

    /**
     * Live Ready logs still on disk after repairing {@code ink_hash} to the file
     * sha256 — Prepare reports these as {@code held_logs}.
     */
    default List<HeldLiveLog> heldLiveLogs() {
        return List.of();
    }

    /**
     * Tombstone live Ready rows whose {@code .zdl} is gone so cloud zombies are
     * pushed away during Prepare (Boox SoT).
     *
     * @return how many rows were tombstoned
     */
    default int tombstoneLiveLogsMissingFiles() {
        return 0;
    }

    /** One on-disk Ready log Prepare will keep in the cloud restore set. */
    record HeldLiveLog(String id, String inkHash, long inkBytes) {}

    void markSynced(long now);

    int outboxSize();

    /** First leftover outbox row, named for a Prepare failure. Empty when the outbox is empty. */
    default String unfinishedPrepareChange() {
        return "";
    }

    /** Epoch millis of the last sync pass that drained the outbox; 0 if never. */
    default long lastSyncedAt() {
        return 0L;
    }

    /**
     * Device-only freeze gate: sign-in restore until first full cloud seed
     * completes. Survives process death; UI and sync both read this one flag.
     */
    default boolean isRestoring() {
        return false;
    }

    default void setRestoring(boolean restoring) {
    }

    /** Live (non-deleted) notebooks after a restore pull — for completion copy. */
    default int liveNotebookCount() {
        return 0;
    }

    /**
     * Sum of Ready slice counts from on-disk .zdl headers (no full replay).
     * Includes Scratchpad when present.
     */
    default int livePageCountPeek() {
        return 0;
    }

    /**
     * Defensive: queue never-pushed NOTEBOOK / LOG / LINK ({@code rev == 0}) missing
     * from the outbox. Ready {@code .zdl} is ink push SoT. Used on Sign-In / SyncWorker.
     *
     * @return how many new outbox rows were added
     */
    default int ensureUnsyncedQueued() {
        return 0;
    }

    /**
     * Re-queue every live nested notebook ({@code parent_id != null}) that is not
     * already in the outbox. Heals cases where a child exists only on the device
     * (or parent_id was placed locally) but never landed in Postgres — the web
     * companion builds sub-bars from {@code parent_id} on {@code /web/notebooks}.
     *
     * @return how many new outbox rows were added
     */
    default int queueNestedNotebooksForUpload() {
        return 0;
    }

    /**
     * After a restore pull on a never-synced device: queue untouched seeds when the
     * cloud was empty (brand-new account); if pull adopted real notebooks, drop any
     * leftover local seeds instead of uploading them on top of the restored library.
     */
    default void queuePlaceholderSeedsForUpload() {
    }

    /** Pulls between begin and end reach the UI as one refresh when the outermost batch ends. */
    default void beginRemoteBatch() {
    }

    default void endRemoteBatch() {
    }

    /**
     * Ink pull policy for the current sync pass.
     * {@link InkPullPolicy#LIVE_PUSH_ONLY}: refuse shorter; keep local over remote body.
     * {@link InkPullPolicy#CATCH_UP}: may {@code ADOPT_LONGER} (non-writer / restore).
     */
    enum InkPullPolicy {
        CATCH_UP,
        LIVE_PUSH_ONLY,
        /** Hand-back claim: cloud body is SoT even when shorter than local. */
        CLAIM_ADOPT,
    }

    default void setInkPullPolicy(InkPullPolicy policy) {
    }

    default InkPullPolicy inkPullPolicy() {
        return InkPullPolicy.CATCH_UP;
    }

    default boolean allowRemoteInkAdopt() {
        return inkPullPolicy() == InkPullPolicy.CATCH_UP
                || inkPullPolicy() == InkPullPolicy.CLAIM_ADOPT;
    }

    /**
     * Shared notebook/log/link + small-blob bags for push and pull.
     * Push adds large-file maps; pull adds cursor paging. BOARD bags are gone —
     * Ready {@code .zdl} / LOG is the only ink sync SoT.
     */
    class EntityBag {
        public final List<NotebookEntity> notebooks = new ArrayList<>();
        /** One ink log per notebook. A push sends the whole log, never a torn stroke. */
        public final List<NotebookLogEntity> logs = new ArrayList<>();
        /** Page links. Metadata only: a link copies no ink. */
        public final List<PageLinkEntity> links = new ArrayList<>();
        /**
         * sha256 hex → ink file bytes for small blobs inlined as Base64 in push JSON.
         * Large logs go in {@link PushBatch#blobFiles} instead so Prepare transfer never
         * Base64s a multi-megabyte Scratchpad into the heap.
         */
        public final Map<String, byte[]> blobs = new HashMap<>();

        public boolean isEmpty() {
            return notebooks.isEmpty() && logs.isEmpty() && links.isEmpty();
        }
    }

    final class PushBatch extends EntityBag {
        /** sha256 hex → on-disk ink file for raw PUT /sync/blob/:hash (no Base64). */
        public final Map<String, File> blobFiles = new HashMap<>();
        /** "entity:id" → outbox queued_at snapshot. */
        final Map<String, Long> queuedAt = new HashMap<>();
    }

    record PushResult(String entity, String id, String status, long rev) {
        public static final String APPLIED = "applied";
        public static final String CONFLICT_WON = "conflict_won";
        public static final String CONFLICT_LOST = "conflict_lost";
        public static final String MISSING_BLOB = "missing_blob";
    }

    final class PullPage extends EntityBag {
        public long cursor;
        public boolean hasMore;
    }
}
