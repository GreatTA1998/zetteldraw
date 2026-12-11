package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import com.zetteldraw.penpoc.BuildConfig;
import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background upload of Launch log + crash archive + structured diags to
 * {@code POST /sync/diag}. Wi‑Fi/unmetered + signed-in; size-bounded; deduped
 * by launch id. Never sends ink, tokens, or notebook titles.
 */
public final class DiagnosticsUploader {
    private static final String TAG = "zd-diag-up";
    private static final int LAUNCH_LOG_MAX = 48 * 1024;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zd-diag-upload");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean inflight = new AtomicBoolean(false);

    private DiagnosticsUploader() {
    }

    /** Call after app start and after sync; best-effort. */
    public static void schedule(Context ctx) {
        Context app = ctx.getApplicationContext();
        IO.execute(() -> runOnce(app, false));
    }

    /** Settings → Send now. */
    public static void sendNow(Context ctx) {
        Context app = ctx.getApplicationContext();
        IO.execute(() -> runOnce(app, true));
    }

    private static void runOnce(Context app, boolean force) {
        if (!inflight.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!DiagnosticsPrefs.enabled(app)) {
                return;
            }
            SyncConfig config = SyncConfig.load(app);
            if (!config.hasGoogleAccount() || config.accessToken().isEmpty()) {
                return;
            }
            if (!force && !unmeteredWifi(app)) {
                return;
            }
            SyncClient client = new SyncClient(config, ZettelDatabase.SCHEMA_VERSION);
            int launch = LaunchLog.launchNumber();

            String crash = CrashArchive.readPending(app);
            if (crash != null && !crash.isEmpty()) {
                postBody(client, config, "crash", launch, crash);
                CrashArchive.clearPending(app);
            }

            if (force || !DiagnosticsPrefs.launchAlreadyUploaded(app, launch) || LaunchLog.hasUnsent()) {
                String text = LaunchLog.all();
                if (text.length() > LAUNCH_LOG_MAX) {
                    text = text.substring(text.length() - LAUNCH_LOG_MAX);
                }
                if (!text.isEmpty()) {
                    postBody(client, config, "launch_log", launch, text);
                    LaunchLog.markSent(launch, LaunchLog.lineCount());
                    DiagnosticsPrefs.markUploaded(app, launch);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "diagnostics upload failed", t);
            LaunchLog.mark("diagnostics upload failed: " + t.getMessage());
        } finally {
            inflight.set(false);
        }
    }

    private static void postBody(SyncClient client, SyncConfig config, String phase,
                                 int launch, String body) {
        try {
            JSONObject json = new JSONObject()
                    .put("device_id", config.deviceId())
                    .put("app_version", BuildConfig.VERSION_CODE)
                    .put("launch_id", launch)
                    .put("phase", phase)
                    .put("body", body)
                    .put("counts", memoryCounts());
            client.postDiagBestEffort(json);
        } catch (Exception e) {
            Log.w(TAG, "post " + phase + " failed", e);
        }
    }

    static JSONObject memoryCounts() {
        Runtime rt = Runtime.getRuntime();
        try {
            return new JSONObject()
                    .put("mem_max", rt.maxMemory())
                    .put("mem_total", rt.totalMemory())
                    .put("mem_free", rt.freeMemory());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static boolean unmeteredWifi(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network net = cm.getActiveNetwork();
        if (net == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        if (caps == null) {
            return false;
        }
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }
}
