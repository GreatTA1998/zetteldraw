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
 * <p>Live writer: ink is push-only — pull must not adopt remote over local.
 * Non-writer / first restore: catch-up adopt via {@link InkLogSync}.
 */
public final class SyncEngine {
    private static final String TAG = "SyncEngine";
    static final int PUSH_BATCH = 50;
    static final int PULL_LIMIT = 200;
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
    private final InkLogSync inkLogSync;
    /** Prepare only: post-push pull may hit orphan conflict blobs after storage cutover. */
    private boolean tolerateMissingInkPull;

    public SyncEngine(SyncStore store, SyncClient client, SyncConfig config, LongSupplier clock) {
        this.store = store;
        this.client = client;
        this.config = config;
        this.clock = clock;
        this.inkLogSync = new InkLogSync(store, client);
    }

    public static final class Result {
        public int pushed;
        public int pulledNotebooks;
        /** True when this pass pulled before pushing (cloud seeded a new device). */
        public boolean restoredFromCloud;
        /**
         * True when the server refused write access because another Boox is the
         * live writer (or Hand off is waiting for a different device).
         */
        public boolean blockedAsNonWriter;
        public String writerBlockMessage;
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
            // First sync / resume: cloud seeds until markSynced. Cursor advances so
            // Retry resumes mid-pull instead of wiping local rows.
            boolean restoring = store.lastSyncedAt() == 0L;
            boolean coldRestore = restoring && store.pullCursor() == 0L;
            int restoreTotal = 0;
            int[] restoreDone = {0};
            diag.phase(coldRestore ? "restore_start" : restoring ? "restore_resume" : "sync_start");
            if (coldRestore) {
                store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
                restoreTotal = restoreLogTotal();
                diag.phase("restore_pull", counts(restoreDone[0], restoreTotal, 0));
                emit(onProgress, restoreTotal > 0
                        ? "Restoring 0 of " + restoreTotal
                        : "Restoring from cloud…");
                try {
                    pull(result, onProgress, restoreDone, restoreTotal);
                } catch (IOException e) {
                    diag.fail("restore_pull", e, counts(restoreDone[0], restoreTotal, result.pulledNotebooks));
                    throw e;
                }
                result.restoredFromCloud = true;
            }
            boolean live = claimLiveWriter(result);
            if (live) {
                // Live writer: push-only for ink. Pull may update meta; never adopt
                // remote ink over local (InkLogApply KEEP_LIVE_LOCAL).
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                if (coldRestore) {
                    store.queuePlaceholderSeedsForUpload();
                }
                store.ensureUnsyncedQueued();
                diag.phase("push");
                push(result);
            } else {
                // Non-writer: read catch-up only.
                store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
                diag.phase("non_writer_pull");
            }
            // One pull + deferred error: non-writer still runs length sync first.
            IOException pullError = null;
            if (live || !coldRestore) {
                try {
                    if (restoring && !coldRestore) {
                        restoreTotal = restoreLogTotal();
                        restoreDone[0] = 0;
                        diag.phase("restore_pull", counts(0, restoreTotal, 0));
                        emit(onProgress, restoreTotal > 0
                                ? "Restoring 0 of " + restoreTotal
                                : "Resuming restore…");
                        pull(result, onProgress, restoreDone, restoreTotal);
                        result.restoredFromCloud = true;
                    } else {
                        pull(result, null, null, 0);
                    }
                } catch (IOException e) {
                    pullError = e;
                    String when = live ? "after live push" : "before length sync";
                    Log.w(TAG, "pull failed " + when, e);
                    LaunchLog.mark("pull failed " + when + ": " + e.getMessage());
                    diag.fail(restoring ? "restore_pull" : "pull", e,
                            counts(restoreDone[0], restoreTotal, result.pulledNotebooks));
                }
            }
            if (!live) {
                diag.phase("length_sync");
                result.pulledNotebooks += inkLogSync.syncLengths();
            }
            if (pullError != null) {
                if (tolerateMissingInkPull && live && isMissingInkBlob(pullError)) {
                    LaunchLog.mark("prepare: ignore pull missing ink after live push: "
                            + pullError.getMessage());
                } else {
                    throw pullError;
                }
            }
            if (live && store.outboxSize() == 0) {
                // Live length work = push + refuse shorter on pull — not log-heads adopt.
                store.markSynced(clock.getAsLong());
            }
            JSONObject c = counts(restoreDone[0], restoreTotal, result.pulledNotebooks);
            try {
                c.put("pushed", result.pushed);
            } catch (JSONException ignored) {
            }
            diag.done(result.restoredFromCloud ? "restore_done" : "sync_done", c, null);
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
    public Result prepareTransfer(Consumer<String> onProgress) throws IOException {
        GATE.lock();
        tolerateMissingInkPull = true;
        try {
            // Boox SoT: drop local Ready rows with no file, repair hashes, PUT blobs,
            // push meta, then tell the server which logs this device still holds.
            emit(onProgress, "Queuing notebooks…");
            int gone = store.tombstoneLiveLogsMissingFiles();
            if (gone > 0) {
                LaunchLog.mark("prepare tombstoned " + gone + " live log(s) with no file");
            }
            java.util.List<SyncStore.HeldLiveLog> held = store.heldLiveLogs();
            store.queueAllLiveLogsForUpload();
            uploadLocalInkBlobs(onProgress);
            emit(onProgress, "Syncing changes…");
            Result result = runLocked(null);
            if (result.blockedAsNonWriter) {
                return result;
            }
            held = store.heldLiveLogs();
            uploadLocalInkBlobs(onProgress);
            if (store.outboxSize() != 0) {
                throw new IOException("Sync still has " + store.outboxSize()
                        + " change(s) waiting. Wait until caught up, then Prepare transfer again.");
            }
            emit(onProgress, "Confirming backup…");
            client.prepareTransfer(config.deviceId(), deviceLabel(), held);
            return result;
        } finally {
            tolerateMissingInkPull = false;
            GATE.unlock();
        }
    }

    /** Idempotent PUT of each on-disk Ready log; server skips hashes it already has. */
    private void uploadLocalInkBlobs(Consumer<String> onProgress) throws IOException {
        List<SyncStore.LocalInkBlob> blobs = store.localInkBlobs();
        for (SyncStore.LocalInkBlob blob : blobs) {
            emit(onProgress, InkCompaction.uploading(blob.label(), blob.file().length()));
            client.putBlob(blob.hash(), blob.file(), config.deviceId());
        }
        LaunchLog.mark("prepare blob re-upload " + blobs.size() + " local Ready log(s)");
    }

    private static void emit(Consumer<String> onProgress, String message) {
        if (onProgress != null) {
            onProgress.accept(message);
        }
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
            client.claimWriter(config.deviceId(), deviceLabel());
            return true;
        } catch (SyncClient.NotLiveWriter e) {
            result.blockedAsNonWriter = true;
            result.writerBlockMessage = e.serverMessage;
            return false;
        }
    }

    static String deviceLabel() {
        String model = Build.MODEL;
        return model == null || model.isEmpty() ? "Boox" : model;
    }

    private void push(Result result) throws IOException {
        for (int round = 0; round < MAX_ROUNDS; round++) {
            int before = store.outboxSize();
            SyncStore.PushBatch batch = store.pendingPush(PUSH_BATCH);
            if (batch.isEmpty()) {
                return;
            }
            List<SyncStore.PushResult> results;
            try {
                for (Map.Entry<String, File> e : batch.blobFiles.entrySet()) {
                    client.putBlob(e.getKey(), e.getValue(), config.deviceId());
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
            if (store.outboxSize() >= before) {
                return;
            }
        }
    }

    private void pull(Result result, Consumer<String> onProgress, int[] restoreDone, int restoreTotal)
            throws IOException {
        for (int round = 0; round < MAX_ROUNDS; round++) {
            SyncStore.PullPage page;
            try {
                page = SyncProtocol.pullPage(client.pull(store.pullCursor(), PULL_LIMIT));
            } catch (JSONException e) {
                throw new IOException("bad pull response", e);
            }
            fetchMissingBlobs(page, onProgress, restoreDone, restoreTotal);
            store.applyPull(page);
            result.pulledNotebooks += page.notebooks.size();
            if (!page.hasMore) {
                return;
            }
        }
    }

    /**
     * Pull JSON omits large Base64 blobs. Skip getBlob when local log hash
     * already matches (applyPull meta-only omit). BOARD blobs are not fetched —
     * Hand-off requires Ready-cover; catch-up ink is LOG-only.
     */
    private void fetchMissingBlobs(SyncStore.PullPage page, Consumer<String> onProgress,
                                   int[] restoreDone, int restoreTotal) throws IOException {
        for (NotebookLogEntity log : page.logs) {
            if (onProgress != null && restoreDone != null && log.deletedAt == null) {
                restoreDone[0]++;
                emit(onProgress, restoreTotal > 0
                        ? "Restoring " + Math.min(restoreDone[0], restoreTotal) + " of " + restoreTotal
                        : "Restoring " + restoreDone[0] + "…");
            }
            ensureBlob(page.blobs, log.inkHash, log.deletedAt, store.localInkLogHash(log.id));
        }
    }

    private void ensureBlob(Map<String, byte[]> blobs, String hash, Long deletedAt, String localHash)
            throws IOException {
        if (hash == null || deletedAt != null || blobs.containsKey(hash) || hash.equals(localHash)) {
            return;
        }
        blobs.put(hash, client.getBlob(hash));
    }
}
