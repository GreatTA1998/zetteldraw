package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.zetteldraw.penpoc.BuildConfig;
import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONException;
import org.json.JSONObject;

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
        // Once/versionCode: heal nested notebook outbox (web sub-bars).
        if (SyncConfig.needsNestingRepair(getApplicationContext())) {
            int nested = store.queueNestedNotebooksForUpload();
            SyncConfig.markNestingRepairDone(getApplicationContext());
            LaunchLog.mark("nesting repair queued " + nested + " notebook(s)");
        }
        SyncClient client = new SyncClient(config, ZettelDatabase.SCHEMA_VERSION);
        SyncEngine engine = new SyncEngine(
                store,
                client,
                config,
                ZettelDatabase.SCHEMA_VERSION,
                System::currentTimeMillis);
        try {
            SyncEngine.Result r = engine.run();
            if (r.blockedAsNonWriter) {
                Log.w(TAG, "not live writer: " + r.writerBlockMessage);
                SyncConfig.setWriterBlockMessage(getApplicationContext(), r.writerBlockMessage);
                LaunchLog.mark("sync pull-only: not live writer — " + r.writerBlockMessage);
                return Result.success();
            }
            SyncConfig.setWriterBlockMessage(getApplicationContext(), "");
            SyncConfig.clearSessionExpired(getApplicationContext());
            String detail = "pushed " + r.pushed + ", pulled " + r.pulledNotebooks + " notebooks"
                    + (r.restoredFromCloud ? " (cloud seed)" : "");
            Log.i(TAG, "sync ok: " + detail);
            LaunchLog.mark("sync ok in " + (SystemClock.uptimeMillis() - started) + " ms: " + detail);
            uploadLaunchLog(client, config);
            return Result.success();
        } catch (SyncClient.SchemaMismatch e) {
            return halt("schema mismatch: app " + ZettelDatabase.SCHEMA_VERSION + ", server " + e.serverVersion,
                    "sync stopped: schema mismatch, server " + e.serverVersion, Result.failure());
        } catch (SyncClient.SessionExpired e) {
            SyncConfig.markSessionExpired(getApplicationContext());
            return halt(e.getMessage(), "sync stopped: sign-in expired", Result.failure());
        } catch (SyncClient.NotLiveWriter e) {
            SyncConfig.setWriterBlockMessage(getApplicationContext(), e.serverMessage);
            return halt("not live writer: " + e.serverMessage,
                    "sync stopped: not live writer — " + e.serverMessage, Result.success());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "sync failed, will retry", e);
            LaunchLog.mark("sync failed after " + (SystemClock.uptimeMillis() - started) + " ms, will retry: " + e);
            return Result.retry();
        }
    }

    private static Result halt(String log, String mark, Result result) {
        Log.w(TAG, log);
        LaunchLog.mark(mark);
        return result;
    }

    /** Best effort: a server without the endpoint, or any failure, only costs a log line. */
    private static void uploadLaunchLog(SyncClient client, SyncConfig config) {
        if (!LaunchLog.hasUnsent()) {
            return;
        }
        int launch = LaunchLog.launchNumber();
        int lines = LaunchLog.lineCount();
        try {
            client.uploadDeviceLog(new JSONObject()
                    .put("device_id", config.deviceId())
                    .put("app_version", BuildConfig.VERSION_CODE)
                    .put("launch", launch)
                    .put("text", LaunchLog.all()));
            LaunchLog.markSent(launch, lines);
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "launch log upload failed", e);
            LaunchLog.mark("launch log upload failed: " + e.getMessage());
        }
    }
}
