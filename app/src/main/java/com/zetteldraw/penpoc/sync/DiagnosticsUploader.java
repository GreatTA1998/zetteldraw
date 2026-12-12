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
 * Streams Launch log + crash/ANR to {@code POST /sync/diag} while the Settings
 * checkbox is on and the network is unmetered. Cursor skips accepted lines.
 */
public final class DiagnosticsUploader {
    private static final String TAG = "zd-diag-up";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zd-diag-upload");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean looping = new AtomicBoolean(false);
    private static final Object gate = new Object();
    private static volatile Context app;
    private static long waitMs = 15_000L;

    private DiagnosticsUploader() {
    }

    static Context appContext() {
        return app;
    }

    static boolean streaming() {
        return app != null && DiagnosticsPrefs.enabled(app) && unmeteredWifi(app);
    }

    public static void schedule(Context ctx) {
        app = ctx.getApplicationContext();
        if (looping.compareAndSet(false, true)) {
            IO.execute(DiagnosticsUploader::loop);
        }
    }

    /** Tick now. Used when the checkbox turns on, so the first upload is not delayed. */
    public static void kick(Context ctx) {
        schedule(ctx);
        waitMs = 15_000L;
        synchronized (gate) {
            gate.notifyAll();
        }
    }

    static String status(boolean enabled, boolean signedIn, boolean wifi, String hhmm) {
        if (!enabled) {
            return "Off";
        }
        if (!signedIn) {
            return "Not signed in";
        }
        if (!wifi) {
            return "Waiting for Wi-Fi";
        }
        if (hhmm == null || hhmm.isEmpty()) {
            return "Streaming";
        }
        return "Streaming - last sent " + hhmm;
    }

    public static String statusLine(Context ctx) {
        SyncConfig config = SyncConfig.load(ctx);
        boolean signedIn = config.hasGoogleAccount() && !config.accessToken().isEmpty();
        long sent = DiagnosticsPrefs.lastSent(ctx);
        String hhmm = sent <= 0 ? "" : new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(new java.util.Date(sent));
        return status(DiagnosticsPrefs.enabled(ctx), signedIn, unmeteredWifi(ctx), hhmm);
    }

    private static void loop() {
        while (true) {
            boolean ok = true;
            try {
                if (app != null) {
                    ok = tick(app);
                }
            } catch (Throwable t) {
                Log.w(TAG, "diagnostics stream failed", t);
                ok = false;
            }
            waitMs = ok ? 15_000L : Math.min(Math.max(waitMs, 15_000L) * 2, 300_000L);
            synchronized (gate) {
                try {
                    gate.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static boolean tick(Context app) {
        SyncConfig config = SyncConfig.load(app);
        boolean signedIn = config.hasGoogleAccount() && !config.accessToken().isEmpty();
        if (!allow(DiagnosticsPrefs.enabled(app), signedIn, unmeteredWifi(app))) {
            return true;
        }
        SyncClient client = new SyncClient(config, ZettelDatabase.SCHEMA_VERSION);
        int launch = LaunchLog.launchNumber();
        boolean ok = true;
        String crash = CrashArchive.readPending(app);
        if (crash != null && !crash.isEmpty()) {
            ok = postBody(client, config, "crash", launch, crash);
            if (ok) {
                CrashArchive.clearPending(app);
            }
        }
        String all = LaunchLog.all();
        int cursor = DiagBatch.clamp(all, DiagnosticsPrefs.cursor(app));
        String batch = DiagBatch.next(all, cursor);
        if (!batch.isEmpty()) {
            boolean sent = postBody(client, config, "launch_log", launch, batch);
            if (sent) {
                DiagnosticsPrefs.setCursor(app, cursor + batch.length());
            }
            ok = ok && sent;
        }
        return ok;
    }

    private static boolean postBody(SyncClient client, SyncConfig config, String phase,
                                    int launch, String body) {
        try {
            boolean sent = client.postDiag(new JSONObject()
                    .put("device_id", config.deviceId())
                    .put("app_version", BuildConfig.VERSION_CODE)
                    .put("launch_id", launch)
                    .put("phase", phase)
                    .put("body", body));
            if (sent) {
                DiagnosticsPrefs.markSent(app);
            }
            return sent;
        } catch (Exception e) {
            Log.w(TAG, "post " + phase + " failed", e);
            return false;
        }
    }

    static boolean allow(boolean enabled, boolean signedIn, boolean unmetered) {
        return enabled && signedIn && unmetered;
    }

    static boolean unmeteredWifi(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        if (cm == null) {
            return false;
        }
        Network net = cm.getActiveNetwork();
        NetworkCapabilities caps = net == null ? null : cm.getNetworkCapabilities(net);
        return caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }
}
