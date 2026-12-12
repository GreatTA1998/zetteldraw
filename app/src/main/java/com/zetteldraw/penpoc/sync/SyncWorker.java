package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import java.io.IOException;

/** WorkManager entry point. Network errors retry with WorkManager's backoff. */
public final class SyncWorker extends Worker {
    private static final String TAG = "zd-sync";

    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        SyncConfig config = SyncConfig.load(getApplicationContext());
        if (!config.enabled()) {
            return Result.success();
        }
        LaunchLog.mark("sync started (attempt " + (getRunAttemptCount() + 1) + ")");
        long started = SystemClock.uptimeMillis();
        com.zetteldraw.penpoc.data.SyncStore store = ZettelData.repository(getApplicationContext());
        // UI owns restore (progress + freeze shell); do not claim/push under the flag.
        if (store.isRestoring()
                || (!config.accessToken().isEmpty() && store.lastSyncedAt() == 0L
                && store.pullCursor() == 0L)) {
            LaunchLog.mark("sync skipped: restore freeze");
            return Result.success();
        }
        // Once/versionCode: heal nested notebook outbox (web sub-bars).
        if (SyncConfig.needsNestingRepair(getApplicationContext())) {
            int nested = store.queueNestedNotebooksForUpload();
            SyncConfig.markNestingRepairDone(getApplicationContext());
            LaunchLog.mark("nesting repair queued " + nested + " notebook(s)");
        }
        SyncClient client = new SyncClient(config, ZettelDatabase.SCHEMA_VERSION);
        SyncEngine engine = new SyncEngine(store, client, config, System::currentTimeMillis);
        try {
            SyncEngine.Result r = engine.run(line -> {
                if (SyncConfig.HANDOFF_FINISHING.equals(line)) {
                    SyncConfig.noteLease(getApplicationContext(), false, line,
                            SyncConfig.sotLabel(getApplicationContext()),
                            SyncConfig.sotSince(getApplicationContext()));
                }
            });
            if (r.blockedAsNonWriter) {
                Log.w(TAG, "not live writer: " + r.writerBlockMessage);
                SyncConfig.noteLease(getApplicationContext(), false, r.writerBlockMessage, r.sotLabel, r.sotSince);
                LaunchLog.mark("sync frozen: not live writer — " + r.writerBlockMessage);
                return Result.success();
            }
            try {
                org.json.JSONObject w = client.writerStatus();
                SyncConfig.noteWriterAnswer(getApplicationContext(), config.deviceId(),
                        w.optString("device_id", ""),
                        w.optString("device_label", ""), w.optLong("claimed_at", 0L),
                        w.optBoolean("handoff_open", false),
                        w.optBoolean("transfer_prepared", false),
                        w.optString("state", ""));
            } catch (Exception ignored) {
                // Keep the last lease if the status read fails after a finished sync.
            }
            SyncConfig.clearSessionExpired(getApplicationContext());
            String detail = "pushed " + r.pushed + ", pulled " + r.pulledNotebooks + " notebooks"
                    + (r.restoredFromCloud ? " (cloud seed)" : "");
            Log.i(TAG, "sync ok: " + detail);
            LaunchLog.mark("sync ok in " + (SystemClock.uptimeMillis() - started) + " ms: " + detail);
            DiagnosticsUploader.schedule(getApplicationContext());
            return Result.success();
        } catch (SyncClient.SchemaMismatch e) {
            DiagnosticsUploader.schedule(getApplicationContext());
            return halt("schema mismatch: app " + ZettelDatabase.SCHEMA_VERSION + ", server " + e.serverVersion,
                    "sync stopped: schema mismatch, server " + e.serverVersion, Result.failure());
        } catch (SyncClient.SessionExpired e) {
            SyncConfig.markSessionExpired(getApplicationContext());
            DiagnosticsUploader.schedule(getApplicationContext());
            return halt(e.getMessage(), "sync stopped: sign-in expired", Result.failure());
        } catch (SyncClient.NotLiveWriter e) {
            SyncConfig.setWriterBlockMessage(getApplicationContext(), e.serverMessage);
            DiagnosticsUploader.schedule(getApplicationContext());
            return halt("not live writer: " + e.serverMessage,
                    "sync stopped: not live writer — " + e.serverMessage, Result.success());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "sync failed, will retry", e);
            LaunchLog.mark("sync failed after " + (SystemClock.uptimeMillis() - started) + " ms, will retry: " + e);
            DiagnosticsUploader.schedule(getApplicationContext());
            return Result.retry();
        }
    }

    private static Result halt(String log, String mark, Result result) {
        Log.w(TAG, log);
        LaunchLog.mark(mark);
        return result;
    }
}
