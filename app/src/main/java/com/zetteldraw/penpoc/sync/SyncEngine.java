package com.zetteldraw.penpoc.sync;

import android.os.Build;

import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Sync &amp; Prepare state machine (4 local states: RESTORING, LIVE_WRITER, PREPARING, FROZEN_NON_WRITER).
 *
 * <p>Live Google writer is strictly push-only (I-8). Handoff pulls to {@code handoff_rev} before
 * committing the claim (I-7). Prepare runs a single unlocked manifest pass diffed against
 * {@code GET /sync/log-heads} (I-9). Non-writer stays frozen.
 */
public final class SyncEngine {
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
    /** Prepare UI line; null outside {@link #prepareTransfer}. */
    private Consumer<String> progress;
    private long failedRev = -1L;
    private String failedReason = "";
    /** Cancel button during Prepare; null outside that pass. */
    private java.util.function.BooleanSupplier prepareCancelled;
    private long prepareDeadlineMs;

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
        progress = onProgress;
        SyncDiag diag = new SyncDiag(client, config);
        client.negotiateSchema();
        Result result = new Result();
        store.beginRemoteBatch();
        try {
            boolean google = !config.accessToken().isEmpty();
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
                emit(onProgress, restoreTotal > 0 ? "Restoring 0 of " + restoreTotal : (cold ? "Restoring…" : "Resuming restore…"));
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

            boolean[] pulledForHandoff = {false};
            boolean live = claimLiveWriter(result, diag, pulledForHandoff);
            fillWriterStatusIfMissing(result);
            if (live) {
                // Legacy server fallback: if claim returned "claimed" directly without pull_required.
                if ("claimed".equals(result.claimStatus) && !pulledForHandoff[0] && !result.restoredFromCloud) {
                    store.setInkPullPolicy(SyncStore.InkPullPolicy.CLAIM_ADOPT);
                    diag.phase("handoff_catch_up");
                    pull(result, null, null, 0);
                }
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                if (result.restoredFromCloud) {
                    store.queuePlaceholderSeedsForUpload();
                }
                store.ensureUnsyncedQueued();
                diag.phase("push");
                push(result, false);
                // Live Google writer is strictly push-only (I-8); legacy device-token mode still pulls.
                if (!google && !result.restoredFromCloud) {
                    pull(result, null, null, 0);
                }
            } else {
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);
                diag.phase("non_writer_frozen");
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
            diag.done(result.restoredFromCloud ? "restore_complete" : "sync_done", c, null);
        } catch (IOException e) {
            diag.fail("sync_failed", e, null);
            throw e;
        } finally {
            progress = null;
            store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
            store.endRemoteBatch();
        }
        return result;
    }

    /**
     * Single-pass bounded Prepare (I-9): verify lease, hash local live logs once outside the Room
     * lock, diff against {@code GET /sync/log-heads}, upload and push only what differs, then seal.
     */
    public Result prepareTransfer(Consumer<String> onProgress,
                                  java.util.function.BooleanSupplier cancelled) throws IOException {
        GATE.lock();
        progress = onProgress;
        prepareCancelled = cancelled;
        prepareDeadlineMs = System.currentTimeMillis() + 8 * 60_000L;
        SyncDiag diag = new SyncDiag(client, config);
        Result result = new Result();
        try {
            if (!PrepareGate.restoreComplete(store.isRestoring(), store.lastSyncedAt(), store.pullCursor(), 0L)) {
                throw new IOException("Restore in progress");
            }
            client.negotiateSchema();
            store.beginRemoteBatch();
            try {
                boolean[] pulledForHandoff = {false};
                boolean live = claimLiveWriter(result, diag, pulledForHandoff);
                fillWriterStatusIfMissing(result);
                if (!live) return result;
                if ("claimed".equals(result.claimStatus) && !pulledForHandoff[0]) {
                    store.setInkPullPolicy(SyncStore.InkPullPolicy.CLAIM_ADOPT);
                    pull(result, null, null, 0);
                }
                store.setInkPullPolicy(SyncStore.InkPullPolicy.LIVE_PUSH_ONLY);

                checkPrepareCancelled();
                int gone = store.tombstoneLiveLogsMissingFiles();
                if (gone > 0) LaunchLog.mark("prepare tombstoned " + gone + " live log(s) with no file");

                emit(onProgress, "Checking local notebooks…");
                List<SyncStore.LiveLogEntry> manifest = store.localLiveLogs();
                Map<String, CloudHead> cloudHeads = fetchLogHeads();

                List<SyncStore.LiveLogEntry> toUpload = new ArrayList<>();
                List<String> toQueue = new ArrayList<>();
                for (SyncStore.LiveLogEntry entry : manifest) {
                    CloudHead head = cloudHeads.get(entry.id());
                    boolean matchesCloud = head != null
                            && entry.inkHash().equals(head.hash)
                            && entry.inkBytes() == head.bytes
                            && entry.rev() > 0;
                    if (matchesCloud) {
                        store.rememberRemoteInkHash(entry.inkHash());
                    } else {
                        toUpload.add(entry);
                        toQueue.add(entry.id());
                    }
                }

                uploadEntries(toUpload, onProgress);
                store.queueLogsForUpload(toQueue);
                store.ensureUnsyncedQueued();

                if (store.outboxSize() > 0) {
                    emit(onProgress, "Syncing " + store.outboxSize() + " change(s)…");
                    push(result, true);
                    if (result.blockedAsNonWriter) return result;
                }
                if (store.outboxSize() != 0) {
                    throw new IOException(unfinishedPrepare("the cloud push did not clear it"));
                }

                checkPrepareCancelled();
                emit(onProgress, "Confirming backup…");
                sealWithSingleRecovery(manifest, onProgress);
                store.markSynced(clock.getAsLong());
                return result;
            } finally {
                store.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
                store.endRemoteBatch();
            }
        } finally {
            progress = null;
            prepareCancelled = null;
            prepareDeadlineMs = 0L;
            GATE.unlock();
        }
    }

    private void sealWithSingleRecovery(List<SyncStore.LiveLogEntry> manifest,
                                        Consumer<String> onProgress) throws IOException {
        try {
            client.prepareTransfer(config.deviceId(), deviceLabel(), manifest);
        } catch (SyncClient.MissingBlobs missing) {
            LaunchLog.mark("prepare seal reported missing blobs (" + missing.hashes.size() + "), recovering once");
            store.clearRemoteInkHashes();
            List<SyncStore.LiveLogEntry> retryUpload;
            if (missing.hashes.isEmpty()) {
                retryUpload = manifest;
            } else {
                Set<String> wanted = new HashSet<>(missing.hashes);
                retryUpload = new ArrayList<>();
                for (SyncStore.LiveLogEntry entry : manifest) {
                    if (wanted.contains(entry.inkHash())) retryUpload.add(entry);
                }
            }
            uploadEntries(retryUpload, onProgress);
            checkPrepareCancelled();
            emit(onProgress, "Confirming backup…");
            try {
                client.prepareTransfer(config.deviceId(), deviceLabel(), manifest);
            } catch (IOException e) {
                store.clearRemoteInkHashes();
                throw e;
            }
        } catch (IOException e) {
            store.clearRemoteInkHashes();
            throw e;
        }
    }

    private void uploadEntries(List<SyncStore.LiveLogEntry> entries,
                               Consumer<String> onProgress) throws IOException {
        int uploaded = 0;
        for (SyncStore.LiveLogEntry entry : entries) {
            checkPrepareCancelled();
            if (store.isRemoteInkHashKnown(entry.inkHash())) continue;
            emit(onProgress, "Uploading " + (++uploaded) + " · " + entry.label() + " · " + entry.inkBytes() + " bytes");
            LaunchLog.mark("prepare upload " + entry.label() + " bytes=" + entry.inkBytes());
            client.putBlob(entry.inkHash(), entry.file(), config.deviceId());
            store.rememberRemoteInkHash(entry.inkHash());
        }
        LaunchLog.mark("prepare blobs checked=" + entries.size() + " uploaded=" + uploaded);
    }

    private record CloudHead(String hash, long bytes) {}

    private Map<String, CloudHead> fetchLogHeads() throws IOException {
        Map<String, CloudHead> out = new HashMap<>();
        try {
            JSONArray logs = client.logHeads().optJSONArray("logs");
            if (logs == null) return out;
            for (int i = 0; i < logs.length(); i++) {
                JSONObject row = logs.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id", "");
                String hash = row.optString("ink_hash", "");
                long bytes = row.optLong("ink_bytes", -1L);
                if (!id.isEmpty() && !hash.isEmpty()) {
                    out.put(id, new CloudHead(hash, bytes));
                }
            }
        } catch (Exception e) {
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("bad log-heads response", e);
        }
        return out;
    }

    /**
     * Acquire or confirm live-writer lease. Enforces pull-before-claim (I-7): when the server
     * returns {@code pull_required} with {@code handoff_rev}, pull under {@code CLAIM_ADOPT}
     * until {@code pullCursor >= handoff_rev} before retrying {@code claim-writer} to commit.
     */
    private boolean claimLiveWriter(Result result, SyncDiag diag, boolean[] pulledForHandoff) throws IOException {
        RoomBoardRepository repo = store instanceof RoomBoardRepository r ? r : null;
        if (repo != null) resumeConverge(repo);
        if (config.accessToken().isEmpty()) return true;
        try {
            Long orderRev = manifestRev(repo);
            boolean pulled = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                JSONObject resp = client.claimWriter(config.deviceId(), deviceLabel(), store.pullCursor(), orderRev);
                copySotFromJson(result, resp);
                String status = resp.optString("status", "");
                if ("pull_required".equals(status)) {
                    dropStaging(repo);
                    if (pulled) throw new IOException("Handoff still requires pull after catch-up");
                    long targetRev = resp.optLong("handoff_rev", 0L);
                    store.setInkPullPolicy(SyncStore.InkPullPolicy.CLAIM_ADOPT);
                    diag.phase("handoff_catch_up");
                    pull(result, null, null, 0);
                    if (targetRev > 0L && store.pullCursor() < targetRev) {
                        throw new IOException("Handoff pull did not reach server rev " + targetRev);
                    }
                    pulledForHandoff[0] = true;
                    pulled = true;
                    orderRev = null;
                    continue;
                }
                if ("converge_required".equals(status)) {
                    long rev = resp.optLong("page_order_rev", -1L);
                    dropStaging(repo);
                    if (rev < 0L || repo == null) throw new IOException("Hand back page order cannot be applied");
                    if (rev == failedRev) {
                        result.blockedAsNonWriter = true;
                        result.writerBlockMessage = failedReason;
                        return false;
                    }
                    emit(null, SyncConfig.HANDOFF_FINISHING);
                    LaunchLog.mark(SyncConfig.HANDOFF_FINISHING);
                    diag.phase("converge");
                    try {
                        stagePageOrder(repo, resp, client::getBlob);
                    } catch (IOException e) {
                        dropStaging(repo);
                        LaunchLog.mark("converge failed: " + e.getMessage());
                        diag.fail("converge_failed", e, null);
                        if (network(e)) throw e;
                        failedRev = rev;
                        failedReason = "Can't apply the web page edits: " + e.getMessage()
                                + ". Discard them on zetteldraw.com, or restart Zetteldraw to try again.";
                        result.blockedAsNonWriter = true;
                        result.writerBlockMessage = failedReason;
                        return false;
                    }
                    orderRev = rev;
                    continue;
                }
                if (repo != null && manifestRev(repo) != null
                        && resp.optLong("converged_rev", -1L) == manifestRev(repo)) {
                    installConverge(repo);
                } else {
                    dropStaging(repo);
                }
                result.claimStatus = status;
                return true;
            }
            throw new IOException("Hand back did not claim after pull and page order");
        } catch (SyncClient.NotLiveWriter e) {
            dropStaging(repo);
            result.blockedAsNonWriter = true;
            result.writerBlockMessage = e.serverMessage;
            if (!e.sotLabel.isEmpty()) result.sotLabel = e.sotLabel;
            if (e.sotSince > 0L) result.sotSince = e.sotSince;
            return false;
        }
    }

    private static void copySotFromJson(Result result, JSONObject resp) {
        if (resp == null) return;
        String label = resp.optString("sot_label", "");
        long since = resp.optLong("sot_since", 0L);
        if (!label.isEmpty()) result.sotLabel = label;
        if (since > 0L) result.sotSince = since;
    }

    /** Fallback to GET /web/writer only when a legacy server omits sot_label in claim-writer. */
    private void fillWriterStatusIfMissing(Result result) {
        if (!result.sotLabel.isEmpty()) return;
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

    private void push(Result result, boolean retryOnceOnStall) throws IOException {
        int startOutbox = store.outboxSize();
        long t0 = System.nanoTime();
        int rounds = 0;
        int blobPuts = 0;
        int stalled = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            checkPrepareCancelled();
            int before = store.outboxSize();
            SyncStore.PushBatch batch = store.pendingPush(PUSH_BATCH);
            if (batch.isEmpty()) break;
            rounds++;
            List<SyncStore.PushResult> results;
            try {
                for (Map.Entry<String, File> e : batch.blobFiles.entrySet()) {
                    if (store.isRemoteInkHashKnown(e.getKey())) continue;
                    client.putBlob(e.getKey(), e.getValue(), config.deviceId());
                    store.rememberRemoteInkHash(e.getKey());
                    blobPuts++;
                }
                results = SyncProtocol.pushResults(client.push(SyncProtocol.pushBody(batch, client.wireSchema(), config.deviceId())));
            } catch (JSONException e) {
                throw new IOException("bad push response", e);
            } catch (SyncClient.NotLiveWriter e) {
                result.blockedAsNonWriter = true;
                result.writerBlockMessage = e.serverMessage;
                return;
            }
            store.applyPushResults(batch, results);
            for (SyncStore.PushResult pushed : results) {
                if ("forbidden".equals(pushed.status())) {
                    String named = store.unfinishedPrepareChange();
                    if (named == null || named.isEmpty()) named = pushed.entity() + " " + pushed.id();
                    throw new IOException(named + " was rejected: this account does not own the cloud log");
                }
            }
            result.pushed += batch.notebooks.size() + batch.logs.size() + batch.links.size();
            if (progress != null && startOutbox > 0) {
                emit(null, "Syncing changes — " + Math.min(startOutbox, Math.max(0, startOutbox - store.outboxSize())) + " of " + startOutbox);
            }
            if (store.outboxSize() >= before) {
                stalled++;
                if (!retryOnceOnStall || stalled >= 2) break;
            } else {
                stalled = 0;
            }
        }
        if (progress != null) {
            LaunchLog.mark("prepare sync push rounds=" + rounds + " blobPuts=" + blobPuts
                    + " entities=" + result.pushed + " ms=" + msSince(t0));
        }
    }

    private void pull(Result result, Consumer<String> onProgress, int[] restoreDone, int restoreTotal) throws IOException {
        boolean restoring = onProgress != null;
        int limit = restoring ? RESTORE_PULL_LIMIT : PULL_LIMIT;
        long t0 = System.nanoTime();
        int rounds = 0;
        if (progress != null && !restoring) emit(null, "Syncing changes — pulling updates…");
        for (int round = 0; round < MAX_ROUNDS; round++) {
            checkPrepareCancelled();
            SyncStore.PullPage page;
            try {
                page = SyncProtocol.pullPage(client.pull(store.pullCursor(), limit));
            } catch (JSONException e) {
                throw new IOException("bad pull response", e);
            }
            fetchAndApplyLogs(page, onProgress, restoreDone, restoreTotal);
            result.pulledNotebooks += page.notebooks.size();
            rounds++;
            if (!page.hasMore) break;
        }
        if (progress != null && !restoring) {
            LaunchLog.mark("prepare sync pull rounds=" + rounds + " ms=" + msSince(t0));
        }
    }

    /**
     * Pull JSON omits large Base64 blobs. Fetch at most one missing blob at a
     * time, apply immediately, clear {@code page.blobs}.
     */
    private void fetchAndApplyLogs(SyncStore.PullPage page, Consumer<String> onProgress,
                                   int[] restoreDone, int restoreTotal) throws IOException {
        ArrayList<NotebookLogEntity> logs = new ArrayList<>(page.logs);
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

    private String unfinishedPrepare(String why) {
        String named = store.unfinishedPrepareChange();
        if (named == null || named.isEmpty()) named = store.outboxSize() + " change(s)";
        return "Prepare stopped. " + named + " did not finish: " + why
                + ". Cancel is safe. Try Prepare transfer again.";
    }

    private void checkPrepareCancelled() throws IOException {
        if (prepareCancelled != null && prepareCancelled.getAsBoolean()) throw new IOException("Prepare cancelled");
        if (prepareDeadlineMs > 0L && System.currentTimeMillis() > prepareDeadlineMs) {
            throw new IOException("Prepare stopped after 8 minutes. Nothing was handed off. Tap Prepare transfer to try again.");
        }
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

    public static volatile Runnable afterConvergeOp;
    public static volatile int convergeHeld, convergePeak, convergeSnapshots;
    public interface Blobs { byte[] get(String hash) throws IOException; }

    public static void stagePageOrder(RoomBoardRepository repo, JSONObject answer, Blobs blobs) throws IOException {
        ArrayList<JSONObject> logs = validate(answer);
        HashMap<String, String> home = new HashMap<>();
        for (JSONObject log : logs) for (String id : jsonIds(log.optJSONArray("base_page_ids"))) home.put(id, log.optString("log_id"));
        for (JSONObject source : logs) {
            String sid = source.optString("log_id");
            boolean send = false;
            for (JSONObject dest : logs) if (dest != source) for (String page : jsonIds(dest.optJSONArray("page_ids"))) send |= sid.equals(home.get(page));
            if (!send) continue;
            NotebookPaper from = loadWorking(repo, source, blobs);
            try {
                for (JSONObject dest : logs) {
                    if (dest == source) continue;
                    NotebookPaper to = loadWorking(repo, dest, blobs);
                    try {
                        for (String page : jsonIds(dest.optJSONArray("page_ids"))) {
                            if (!sid.equals(home.get(page))) continue;
                            int at = from.indexOfSliceId(page);
                            if (at < 0) throw new IOException(sid + " lost page " + page);
                            from.tearMoveBefore(at, to, to.sliceCount());
                        }
                        writeSidecar(repo, dest.optString("log_id"), to);
                    } finally { dropPaper(); }
                }
                writeSidecar(repo, sid, from);
            } finally { dropPaper(); }
        }
        try {
            JSONArray staged = new JSONArray();
            for (JSONObject log : logs) {
                String id = log.optString("log_id");
                ArrayList<String> want = jsonIds(log.optJSONArray("page_ids"));
                JSONObject row = new JSONObject().put("log_id", id).put("base_hash", log.optString("base_hash")).put("head", log.getJSONObject("head"));
                if (!want.equals(jsonIds(log.optJSONArray("base_page_ids")))) {
                    NotebookPaper paper = loadWorking(repo, log, blobs);
                    try {
                        for (String gone : jsonIds(answer.optJSONArray("deleted"))) {
                            int at = paper.indexOfSliceId(gone);
                            if (at >= 0) paper.tearDelete(at);
                        }
                        HashSet<String> kept = longestKept(want, sliceIds(paper));
                        for (int i = want.size() - 1; i >= 0; i--) {
                            if (kept.contains(want.get(i))) continue;
                            int from = paper.indexOfSliceId(want.get(i));
                            if (from < 0) throw new IOException(id + " missing " + want.get(i));
                            int before = i + 1 < want.size() ? paper.indexOfSliceId(want.get(i + 1)) : paper.sliceCount();
                            paper.tearMoveBefore(from, paper, before < 0 ? paper.sliceCount() : before);
                        }
                        var written = repo.inkFiles().stageDigested(id, "converge", paper::writeCompacted);
                        touched();
                        byte[] bytes = java.nio.file.Files.readAllBytes(written.file().toPath());
                        NotebookPaper check = NotebookPaper.replay(bytes);
                        if (!check.logIs(bytes.length, written.sha256()) || !sliceIds(check).equals(want)) {
                            throw new IOException(id + " sidecar does not match page_ids");
                        }
                        row.put("sha256", written.sha256()).put("length", written.length());
                    } finally { dropPaper(); }
                }
                staged.put(row);
            }
            writeManifest(repo, new JSONObject().put("R", answer.optLong("page_order_rev"))
                    .put("deleted", answer.optJSONArray("deleted")).put("logs", staged).put("confirmed", false));
        } catch (JSONException e) { throw new IOException("Hand back manifest", e); }
    }

    private static ArrayList<JSONObject> validate(JSONObject answer) throws IOException {
        JSONArray raw = answer.optJSONArray("logs");
        if (raw == null) throw new IOException("Hand back page order missing logs");
        ArrayList<JSONObject> logs = new ArrayList<>();
        HashMap<String, Integer> bases = new HashMap<>(), ends = new HashMap<>();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject row = raw.optJSONObject(i), head = row == null ? null : row.optJSONObject("head");
            if (row == null || head == null || row.optString("base_hash").length() != 64
                    || !row.optString("log_id").equals(NotebookPaper.sheetId(notebookOf(row)))
                    || !row.optString("log_id").equals(head.optString("id"))
                    || !row.optString("base_hash").equals(head.optString("ink_hash"))) {
                throw new IOException("Hand back page order log incomplete");
            }
            logs.add(row);
            for (String id : jsonIds(row.optJSONArray("base_page_ids"))) bases.merge(id, 1, Integer::sum);
            for (String id : jsonIds(row.optJSONArray("page_ids"))) ends.merge(id, 1, Integer::sum);
        }
        logs.sort((a, b) -> a.optString("log_id").compareTo(b.optString("log_id")));
        for (String id : jsonIds(answer.optJSONArray("deleted"))) {
            if (bases.getOrDefault(id, 0) != 1) throw new IOException("Hand back delete is not on one base");
            ends.merge(id, 1, Integer::sum);
        }
        if (!bases.equals(ends)) throw new IOException("Hand back page order drops or repeats a page");
        for (JSONObject row : logs) for (String id : jsonIds(row.optJSONArray("page_ids"))) {
            if (jsonIds(row.optJSONArray("base_page_ids")).contains(id)) continue;
            int homes = 0;
            for (JSONObject other : logs) if (other != row && jsonIds(other.optJSONArray("base_page_ids")).contains(id)) homes++;
            if (homes != 1) throw new IOException("Hand back page " + id + " has no single home");
        }
        return logs;
    }

    private static NotebookPaper loadWorking(RoomBoardRepository repo, JSONObject log, Blobs blobs) throws IOException {
        String id = log.optString("log_id");
        File sidecar = repo.inkFiles().sidecar(id);
        boolean base = !sidecar.isFile();
        byte[] bytes = base ? null : java.nio.file.Files.readAllBytes(sidecar.toPath());
        if (base) {
            String hash = log.optString("base_hash");
            bytes = hash.equals(repo.localInkLogHash(id)) ? repo.localLogBytes(id) : blobs.get(hash);
            if (bytes == null || !hash.equals(com.zetteldraw.penpoc.data.InkFileStore.sha256(bytes))) {
                throw new IOException(id + " base bytes do not match");
            }
            NotebookPaper snap = repo.snapshotOpenBase(id, bytes.length, hash);
            if (snap != null) {
                checkBase(id, snap, log, 0);
                convergeSnapshots++;
                holdPaper();
                return snap;
            }
        }
        NotebookPaper paper = NotebookPaper.replay(bytes);
        if (base) { checkBase(id, paper, log, bytes.length); paper.releaseHistory(); }
        holdPaper();
        return paper;
    }

    private static void checkBase(String id, NotebookPaper paper, JSONObject log, int length) throws IOException {
        if (length > 0 && !paper.logIs(length, log.optString("base_hash"))) throw new IOException(id + " base did not replay whole");
        if (!paper.healDamagedSlices().isEmpty() || !sliceIds(paper).equals(jsonIds(log.optJSONArray("base_page_ids")))) {
            throw new IOException(id + " base pages differ");
        }
    }

    private static void writeSidecar(RoomBoardRepository repo, String id, NotebookPaper paper) throws IOException {
        repo.inkFiles().stageDigested(id, "converge", paper::writeCompacted);
        touched();
    }

    private static void writeManifest(RoomBoardRepository repo, JSONObject manifest) throws IOException {
        byte[] bytes = manifest.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        repo.inkFiles().commitTo(repo.inkFiles().stage("manifest", "converge", bytes), repo.inkFiles().manifestFile());
        touched();
    }

    private void resumeConverge(RoomBoardRepository repo) throws IOException {
        JSONObject manifest = readManifest(repo);
        if (manifest == null) repo.inkFiles().dropConvergeTemps();
        else if (manifest.optBoolean("confirmed")) installConverge(repo);
    }

    private static Long manifestRev(RoomBoardRepository repo) {
        JSONObject manifest = repo == null ? null : readManifest(repo);
        return manifest == null ? null : manifest.optLong("R");
    }

    private static JSONObject readManifest(RoomBoardRepository repo) {
        File file = repo.inkFiles().manifestFile();
        if (!file.isFile()) return null;
        try { return new JSONObject(new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8)); }
        catch (Exception e) { return null; }
    }

    private void installConverge(RoomBoardRepository repo) throws IOException {
        JSONObject manifest = readManifest(repo);
        if (manifest == null) return;
        try {
            manifest.put("confirmed", true);
            writeManifest(repo, manifest);
            JSONArray logs = manifest.optJSONArray("logs");
            for (int i = 0; logs != null && i < logs.length(); i++) {
                JSONObject row = logs.getJSONObject(i);
                if (!row.has("sha256")) continue;
                repo.installConverged(SyncProtocol.logFrom(row.getJSONObject("head")), row.getString("base_hash"),
                        repo.inkFiles().sidecar(row.getString("log_id")), row.getString("sha256"), row.getLong("length"));
                touched();
            }
            repo.tombstoneDeletedLinks(jsonIds(manifest.optJSONArray("deleted")));
            touched();
            repo.inkFiles().manifestFile().delete();
            repo.inkFiles().dropConvergeTemps();
            touched();
        } catch (JSONException e) { throw new IOException("Hand back install", e); }
    }

    private static void dropStaging(RoomBoardRepository repo) {
        if (repo == null) return;
        repo.inkFiles().manifestFile().delete();
        repo.inkFiles().dropConvergeTemps();
    }

    private static boolean network(IOException e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.contains("GET /sync/blob/") || m.contains("failed") || m.contains("imeout");
    }

    private static ArrayList<String> sliceIds(NotebookPaper paper) {
        ArrayList<String> ids = new ArrayList<>(paper.sliceCount());
        for (int i = 0; i < paper.sliceCount(); i++) ids.add(paper.sliceId(i));
        return ids;
    }

    private static void holdPaper() { if (++convergeHeld > convergePeak) convergePeak = convergeHeld; }
    private static void dropPaper() { if (convergeHeld > 0) convergeHeld--; }

    public static HashSet<String> longestKept(List<String> desired, List<String> current) {
        HashMap<String, Integer> at = new HashMap<>();
        for (int i = 0; i < current.size(); i++) at.put(current.get(i), i);
        ArrayList<String> present = new ArrayList<>();
        int[] ranks = new int[desired.size()];
        int n = 0;
        for (String id : desired) {
            Integer rank = at.get(id);
            if (rank == null) continue;
            present.add(id);
            ranks[n++] = rank;
        }
        int[] len = new int[n];
        int[] prev = new int[n];
        int best = -1;
        for (int i = 0; i < n; i++) {
            len[i] = 1;
            prev[i] = -1;
            for (int j = 0; j < i; j++) {
                if (ranks[j] < ranks[i] && len[j] + 1 > len[i]) {
                    len[i] = len[j] + 1;
                    prev[i] = j;
                }
            }
            if (best < 0 || len[i] > len[best]) best = i;
        }
        HashSet<String> kept = new HashSet<>();
        for (int i = best; i >= 0; i = prev[i]) kept.add(present.get(i));
        return kept;
    }

    private static String notebookOf(JSONObject row) {
        if (row.isNull("notebook_id")) return null;
        String raw = row.optString("notebook_id", "");
        return raw.isEmpty() || "scratchpad".equals(raw) ? null : raw;
    }

    private static ArrayList<String> jsonIds(JSONArray array) {
        ArrayList<String> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            String id = array.optString(i, "");
            if (!id.isEmpty()) out.add(id);
        }
        return out;
    }

    private static void touched() {
        if (afterConvergeOp != null) afterConvergeOp.run();
    }
}
