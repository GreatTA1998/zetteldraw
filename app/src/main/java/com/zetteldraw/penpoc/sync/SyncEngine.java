package com.zetteldraw.penpoc.sync;

import android.os.Build;
import android.util.Log;

import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.InkCompaction;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One sync pass: claim lease, push (live only), pull, optional length catch-up.
 *
 * <p>Live writer: ink is push-only. Ordinary Prepare does not pull.
 * Non-writer stays read-only. First restore and a handoff take still pull.
 */
public final class SyncEngine {
    private static final String TAG = "SyncEngine";
    static final int PUSH_BATCH = 50;
    /** Steady-state pull page size. */
    static final int PULL_LIMIT = 40;
    /** Restore: smaller pages so one blob+replay fits a 256MB heap. */
    static final int RESTORE_PULL_LIMIT = 12;
    private static final int MAX_ROUNDS = 1000;
    /**
     * One sync/prepare at a time across WorkManager + Settings Prepare transfer.
     * Concurrent passes raced Room refresh delivery and crashed the activity on retry.
     */
    private static final ReentrantLock GATE = new ReentrantLock();

    private final SyncStore store;
    private final SyncClient client;
    private final SyncConfig config;
    private final LongSupplier clock;
    /** Prepare only: a handoff pull may hit orphan conflict blobs after storage cutover. */
    private boolean tolerateMissingInkPull;
    /** Prepare UI line; null outside {@link #prepareTransfer}. */
    private Consumer<String> progress;
    /** Cancel button during Prepare; null outside that pass. */
    private java.util.function.BooleanSupplier prepareCancelled;

    public SyncEngine(SyncStore store, SyncClient client, SyncConfig config, LongSupplier clock) {
        this.store = store;
        this.client = client;
        this.config = config;
        this.clock = clock;
    }

    public static final class Result {
        public int pushed;
        public int pulledNotebooks;
        /** True when this pass pulled before pushing (cloud seeded a new device). */
        public boolean restoredFromCloud;
        /** Live notebook / page totals after a successful cloud seed (for UI + diag). */
        public int restoreNotebooks;
        public int restorePages;
        /**
         * True when the server refused write access because another Boox is the
         * live writer (or Hand off is waiting for a different device).
         */
        public boolean blockedAsNonWriter;
        public String writerBlockMessage;
        /** Claim status: first / already / claimed (hand-off take). Empty when blocked. */
        public String claimStatus = "";
        public String sotLabel = "";
        public long sotSince;
    }

    public Result run() throws IOException {
        return run(null);
    }

    /** {@code onProgress} may run off the main thread (restore / Settings chip). */
    public Result run(Consumer<String> onProgress) throws IOException {
        GATE.lock();
        try {
            return runLocked(onProgress);
        } finally {
            GATE.unlock();
        }
    }

    private Result runLocked(Consumer<String> onProgress) throws IOException {
        SyncDiag diag = new SyncDiag(client, config);
        client.negotiateSchema();
        Result result = new Result();
        store.beginRemoteBatch();
        try {
            // Google + never-synced: one DB freeze flag until cloud seed finishes.
            // Writer claim / push of local state only after that. Cursor advances so
            // Retry / crash resume mid-pull without wiping.
            boolean google = !config.accessToken().isEmpty();
            // pullCursor > 0 means a prior restore already seeded this install.
            // Non-writer passes used to leave lastSyncedAt at 0, which re-entered
            // CATCH_UP restore on every cold start and could overwrite local ink.
            boolean seeded = store.lastSyncedAt() > 0L || store.pullCursor() > 0L;
            if (google && !seeded && !store.isRestoring()) {
                store.setRestoring(true);
            }
            boolean restoring = store.isRestoring();
            int restoreTotal = 0;
            int[] restoreDone = {0};
            if (restoring) {
                boolean cold = store.pullCursor() == 0L;
                diag.phase(cold ? "restore_start" : "restore_resume");
                store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
                restoreTotal = restoreLogTotal();
                diag.phase("restore_pull", counts(restoreDone[0], restoreTotal, 0));
                emit(onProgress, restoreTotal > 0
                        ? "Restoring 0 of " + restoreTotal
                        : (cold ? "Restoring…" : "Resuming restore…"));
                try {
                    pull(result, onProgress, restoreDone, restoreTotal);
                } catch (IOException e) {
                    diag.fail("restore_pull", e, counts(restoreDone[0], restoreTotal, result.pulledNotebooks));
                    throw e;
                }
                store.setRestoring(false);
                result.restoredFromCloud = true;
                result.restoreNotebooks = store.liveNotebookCount();
                result.restorePages = store.livePageCountPeek();
                client.reportRestoreComplete(result.restoreNotebooks, result.restorePages, clock.getAsLong());
            } else {
                diag.phase("sync_start");
            }
            boolean live = claimLiveWriter(result);
            fillWriterStatus(result);
            boolean handoffTake = live && "claimed".equals(result.claimStatus);
            if (live) {
                store.setInkPullPolicy(handoffTake
                        ? SyncStore.InkPullPolicy.CLAIM_ADOPT
                        : SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                if (result.restoredFromCloud) {
                    store.queuePlaceholderSeedsForUpload();
                }
                if (!handoffTake) {
                    store.ensureUnsyncedQueued();
                    diag.phase("push");
                    push(result);
                } else {
                    diag.phase("handoff_catch_up");
                }
            } else {
                // Frozen non-writer: never CATCH_UP-adopt over the local library.
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                diag.phase("non_writer_frozen");
            }
            IOException pullError = null;
            // Lease holder Prepare already has the library. Pulling here only
            // replays this device's own rev bumps. Handoff take and ordinary
            // sync still pull. Frozen non-writer never enters this branch.
            if (!result.restoredFromCloud && live && (progress == null || handoffTake)) {
                try {
                    pull(result, null, null, 0);
                } catch (IOException e) {
                    pullError = e;
                    Log.w(TAG, "pull failed after live push", e);
                    LaunchLog.mark("pull failed after live push: " + e.getMessage());
                    diag.fail("pull", e, counts(0, 0, result.pulledNotebooks));
                }
            }
            if (handoffTake) {
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                store.ensureUnsyncedQueued();
                diag.phase("push");
                push(result);
            }
            if (pullError != null) {
                if (tolerateMissingInkPull && live && isMissingInkBlob(pullError)) {
                    LaunchLog.mark("prepare: ignore pull missing ink after live push: "
                            + pullError.getMessage());
                } else {
                    throw pullError;
                }
            }
            if ((live && store.outboxSize() == 0) || result.restoredFromCloud || !live) {
                store.markSynced(clock.getAsLong());
            }
            JSONObject c = counts(restoreDone[0], restoreTotal, result.pulledNotebooks);
            try {
                c.put("pushed", result.pushed);
                if (result.restoredFromCloud) {
                    c.put("notebooks", result.restoreNotebooks);
                    c.put("pages", result.restorePages);
                    c.put("completed_at", clock.getAsLong());
                }
            } catch (JSONException ignored) {
            }
            // restore_complete is the durable completion event Elton queries server-side.
            diag.done(result.restoredFromCloud ? "restore_complete" : "sync_done", c, null);
        } catch (IOException e) {
            diag.fail("sync_failed", e, null);
            throw e;
        } finally {
            store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
            store.endRemoteBatch();
        }
        return result;
    }

    private static JSONObject counts(int done, int total, int notebooks) {
        try {
            return new JSONObject()
                    .put("logs_done", done)
                    .put("logs_total", total)
                    .put("notebooks", notebooks);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** Best-effort log-heads count for restore progress; 0 when unavailable. */
    private int restoreLogTotal() {
        try {
            return client.logHeads().getJSONArray("logs").length();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Drain outbox (sync), then tell the server this live Boox prepared transfer.
     * Web Hand off stays locked until this succeeds (or lost-device path on web).
     *
     * @param onProgress optional UI line (e.g. bottom snackbar); may be called off the main thread
     */
    /** Flush every queued change, including writes that land mid-pass, then seal. */
    public Result prepareTransfer(Consumer<String> onProgress,
                                  java.util.function.BooleanSupplier cancelled) throws IOException {
        GATE.lock();
        tolerateMissingInkPull = true;
        progress = onProgress;
        prepareCancelled = cancelled;
        store.clearRemoteInkHashes();
        try {
            if (!PrepareGate.restoreComplete(store.isRestoring(), store.lastSyncedAt(), store.pullCursor(), 0L)) {
                throw new IOException("Restore in progress");
            }
            emit(onProgress, "Queuing notebooks…");
            int gone = store.tombstoneLiveLogsMissingFiles();
            if (gone > 0) LaunchLog.mark("prepare tombstoned " + gone + " live log(s) with no file");
            Result result = null;
            for (int pass = 0; pass < 12; pass++) {
                checkPrepareCancelled();
                store.queueAllLiveLogsForUpload();
                uploadLocalInkBlobs(onProgress);
                emit(onProgress, "Syncing changes…");
                result = runLocked(null);
                if (result.blockedAsNonWriter) return result;
                if (store.outboxSize() == 0) { uploadLocalInkBlobs(onProgress); if (store.outboxSize() == 0) break; }
            }
            if (store.outboxSize() != 0) {
                throw new IOException("Couldn't finish uploading " + store.outboxSize() + " remaining change(s). Check Wi-Fi, then tap Prepare transfer.");
            }
            checkPrepareCancelled();
            emit(onProgress, "Confirming backup…");
            client.prepareTransfer(config.deviceId(), deviceLabel(), store.heldLiveLogs());
            return result;
        } finally {
            progress = null;
            prepareCancelled = null;
            store.clearRemoteInkHashes();
            tolerateMissingInkPull = false;
            GATE.unlock();
        }
    }

    private void checkPrepareCancelled() throws IOException {
        if (prepareCancelled != null && prepareCancelled.getAsBoolean()) throw new IOException("Prepare cancelled");
    }

    /**
     * Idempotent PUT of each on-disk Ready log. Skips hashes already confirmed on
     * the host this Prepare gate (second pass + Syncing changes must not re-stream).
     */
    private void uploadLocalInkBlobs(Consumer<String> onProgress) throws IOException {
        List<SyncStore.LocalInkBlob> blobs = store.localInkBlobs();
        int skipped = 0;
        for (int i = 0; i < blobs.size(); i++) {
            SyncStore.LocalInkBlob blob = blobs.get(i);
            if (store.isRemoteInkHashKnown(blob.hash())) {
                skipped++;
                continue;
            }
            emit(onProgress, InkCompaction.uploading(blob.label(), blob.file().length()));
            client.putBlob(blob.hash(), blob.file(), config.deviceId());
            store.rememberRemoteInkHash(blob.hash());
        }
        LaunchLog.mark("prepare blob re-upload " + blobs.size()
                + " local Ready log(s) skipped=" + skipped);
    }

    private void emit(Consumer<String> onProgress, String message) {
        if (onProgress != null) {
            onProgress.accept(message);
        } else if (progress != null) {
            progress.accept(message);
        }
    }

    private static long msSince(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    private static boolean isMissingInkBlob(IOException e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("missing ink blob");
    }

    /** Google accounts must hold the live-writer lease before any push. */
    private boolean claimLiveWriter(Result result) throws IOException {
        if (config.accessToken().isEmpty()) {
            // Legacy device-token sync: server skips the lease.
            return true;
        }
        try {
            JSONObject claimed = client.claimWriter(config.deviceId(), deviceLabel());
            result.claimStatus = claimed.optString("status", "");
            return true;
        } catch (SyncClient.NotLiveWriter e) {
            result.blockedAsNonWriter = true;
            result.writerBlockMessage = e.serverMessage;
            return false;
        }
    }

    private void fillWriterStatus(Result result) {
        try {
            JSONObject w = client.writerStatus();
            result.sotLabel = w.optString("device_label", "");
            result.sotSince = w.optLong("claimed_at", 0L);
        } catch (Exception ignored) {
            // Banner falls back to last persisted SoT if the status GET is down.
        }
    }

    static String deviceLabel() {
        String model = Build.MODEL;
        return model == null || model.isEmpty() ? "Boox" : model;
    }

    private void push(Result result) throws IOException {
        int startOutbox = store.outboxSize();
        long t0 = System.nanoTime();
        int rounds = 0;
        int blobPuts = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            checkPrepareCancelled();
            int before = store.outboxSize();
            SyncStore.PushBatch batch = store.pendingPush(PUSH_BATCH);
            if (batch.isEmpty()) {
                break;
            }
            rounds++;
            List<SyncStore.PushResult> results;
            try {
                for (Map.Entry<String, File> e : batch.blobFiles.entrySet()) {
                    if (store.isRemoteInkHashKnown(e.getKey())) {
                        continue;
                    }
                    client.putBlob(e.getKey(), e.getValue(), config.deviceId());
                    store.rememberRemoteInkHash(e.getKey());
                    blobPuts++;
                }
                results = SyncProtocol.pushResults(
                        client.push(SyncProtocol.pushBody(batch, client.wireSchema(), config.deviceId())));
            } catch (JSONException e) {
                throw new IOException("bad push response", e);
            } catch (SyncClient.NotLiveWriter e) {
                result.blockedAsNonWriter = true;
                result.writerBlockMessage = e.serverMessage;
                return;
            }
            store.applyPushResults(batch, results);
            result.pushed += batch.notebooks.size() + batch.logs.size() + batch.links.size();
            if (progress != null && startOutbox > 0) emit(null, "Syncing changes — "
                    + Math.min(startOutbox, Math.max(0, startOutbox - store.outboxSize()))
                    + " of " + startOutbox + "…");
            if (store.outboxSize() >= before) {
                break;
            }
        }
        if (progress != null) {
            LaunchLog.mark("prepare sync push rounds=" + rounds + " blobPuts=" + blobPuts
                    + " entities=" + result.pushed + " ms=" + msSince(t0));
        }
    }

    private void pull(Result result, Consumer<String> onProgress, int[] restoreDone, int restoreTotal)
            throws IOException {
        boolean restoring = onProgress != null;
        int limit = restoring ? RESTORE_PULL_LIMIT : PULL_LIMIT;
        long t0 = System.nanoTime();
        int rounds = 0;
        if (progress != null && !restoring) {
            emit(null, "Syncing changes — pulling updates…");
        }
        for (int round = 0; round < MAX_ROUNDS; round++) {
            checkPrepareCancelled();
            SyncStore.PullPage page;
            try {
                page = SyncProtocol.pullPage(client.pull(store.pullCursor(), limit));
            } catch (JSONException e) {
                throw new IOException("bad pull response", e);
            }
            // One blob in flight: fetch → apply that log → release (restore OOM fix).
            fetchAndApplyLogs(page, onProgress, restoreDone, restoreTotal);
            result.pulledNotebooks += page.notebooks.size();
            rounds++;
            if (!page.hasMore) {
                break;
            }
        }
        if (progress != null && !restoring) {
            LaunchLog.mark("prepare sync pull rounds=" + rounds + " ms=" + msSince(t0));
        }
    }

    /**
     * Pull JSON omits large Base64 blobs. Fetch at most one missing blob at a
     * time, apply immediately, clear {@code page.blobs}. BOARD blobs are not
     * fetched — Hand-off requires Ready-cover; catch-up ink is LOG-only.
     */
    private void fetchAndApplyLogs(SyncStore.PullPage page, Consumer<String> onProgress,
                                   int[] restoreDone, int restoreTotal) throws IOException {
        java.util.ArrayList<NotebookLogEntity> logs = new java.util.ArrayList<>(page.logs);
        long cursor = page.cursor;
        page.logs.clear();
        // Defer cursor until logs land — mid-page crash must resume these logs.
        page.cursor = 0;
        store.applyPull(page);
        for (int i = 0; i < logs.size(); i++) {
            NotebookLogEntity log = logs.get(i);
            if (onProgress != null && restoreDone != null && log.deletedAt == null) {
                restoreDone[0]++;
                emit(onProgress, restoreTotal > 0
                        ? "Restoring " + Math.min(restoreDone[0], restoreTotal) + " of " + restoreTotal
                        : "Restoring " + restoreDone[0] + "…");
            }
            SyncStore.PullPage one = new SyncStore.PullPage();
            one.logs.add(log);
            // Advance cursor only on the last log of this server page.
            one.cursor = i == logs.size() - 1 ? cursor : 0;
            String hash = log.inkHash;
            if (hash != null && log.deletedAt == null && !hash.equals(store.localInkLogHash(log.id))) {
                byte[] inline = page.blobs.remove(hash);
                one.blobs.put(hash, inline != null ? inline : client.getBlob(hash));
            }
            store.applyPull(one);
            one.blobs.clear();
        }
        if (logs.isEmpty() && cursor > 0) {
            SyncStore.PullPage tail = new SyncStore.PullPage();
            tail.cursor = cursor;
            store.applyPull(tail);
        }
    }
}
