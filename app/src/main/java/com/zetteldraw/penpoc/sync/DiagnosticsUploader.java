package com.zetteldraw.penpoc.sync;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import com.zetteldraw.penpoc.BuildConfig;
import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one diagnostics path: launch-log slices, crash files, and sync breadcrumbs,
 * all fire-and-forget {@code POST /sync/diag}. A failed post never changes sync.
 * Uploads only while the Settings checkbox is on and the network is unmetered.
 */
public final class DiagnosticsUploader {
    private static final String TAG = "zd-diag";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zd-diag");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean looping = new AtomicBoolean(false);
    private static final Object gate = new Object();
    private static volatile Context app;
    private static long waitMs = 15_000L;
    static final int MAX_CHARS = 48 * 1024;
    private static final String PENDING = "crash-pending.txt";
    private static final int TAIL_CHARS = 12_000;
    private static final int STACK_CHARS = 8_000;
    private static final byte[] OOM_FALLBACK =
            "FATAL OutOfMemoryError (minimal record)\n".getBytes(StandardCharsets.UTF_8);
    private static final Pattern STATUS = Pattern.compile("->\\s*(\\d{3})\\b");
    private static final Pattern HASH = Pattern.compile("\\b([0-9a-f]{64})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH = Pattern.compile("(/sync/[A-Za-z0-9_./-]*)");

    private DiagnosticsUploader() {
    }

    static boolean streaming() {
        return app != null && DiagnosticsPrefs.enabled(app) && unmeteredWifi(app);
    }

    public static void schedule(Context ctx) {
        app = ctx.getApplicationContext();
        if (looping.compareAndSet(false, true)) {
            // The wait loop is not the post executor, so a breadcrumb is not stuck behind the 15s sleep.
            Thread t = new Thread(DiagnosticsUploader::loop, "zd-diag");
            t.setDaemon(true);
            t.start();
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

    /** Per sync run. Posts breadcrumbs; the run's result does not depend on them. */
    public static final class Run {
        private final SyncClient client;
        private final SyncConfig config;
        private final long startedAt = SystemClock.uptimeMillis();

        public Run(SyncClient client, SyncConfig config) {
            this.client = client;
            this.config = config;
        }

        public void phase(String phase) {
            note(phase, null, null, null);
        }

        public void phase(String phase, JSONObject counts) {
            note(phase, null, counts, null);
        }

        public void fail(String phase, Throwable error, JSONObject counts) {
            note(phase, error, counts, null);
        }

        public void done(String phase, JSONObject counts, Long bytes) {
            note(phase, null, counts, bytes);
        }

        private void note(String phase, Throwable error, JSONObject counts, Long bytes) {
            if (!streaming() || config == null || config.accessToken().isEmpty()) {
                return;
            }
            final String p = phase == null ? "" : phase.trim();
            if (p.isEmpty()) {
                return;
            }
            IO.execute(() -> {
                try {
                    JSONObject body = envelope(config, p)
                            .put("elapsed_ms", SystemClock.uptimeMillis() - startedAt);
                    JSONObject c = counts != null ? counts : new JSONObject();
                    try {
                        Runtime rt = Runtime.getRuntime();
                        c.put("mem_max", rt.maxMemory());
                        c.put("mem_total", rt.totalMemory());
                        c.put("mem_free", rt.freeMemory());
                    } catch (JSONException ignored) {
                    }
                    body.put("counts", c);
                    if (bytes != null) {
                        body.put("bytes", bytes);
                    }
                    JSONObject last = parseError(error);
                    if (last != null) {
                        body.put("last_error", last);
                    }
                    if (client.postDiag(body) && app != null) {
                        DiagnosticsPrefs.markSent(app);
                    }
                } catch (JSONException | RuntimeException e) {
                    Log.w(TAG, "diag skipped", e);
                }
            });
        }
    }

    /** UncaughtExceptionHandler: write stack + launch-log tail for the next launch. */
    public static void recordThrowable(Context ctx, Thread thread, Throwable e) {
        try {
            String name = thread == null ? "?" : thread.getName();
            String stack = Log.getStackTraceString(e);
            if (stack.length() > STACK_CHARS) {
                stack = stack.substring(0, STACK_CHARS);
            }
            String body = "thread=" + name + "\n" + stack + "\n--- launch log tail ---\n" + safeLaunchTail();
            writePending(ctx, body);
        } catch (OutOfMemoryError oom) {
            writeMinimal(ctx);
        } catch (Throwable ignored) {
            writeMinimal(ctx);
        }
    }

    /** API 30+: record native/ANR/LMK kills the Java handler missed. */
    public static void captureExitInfo(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        if (pendingFile(ctx).isFile()) {
            return;
        }
        try {
            ActivityManager am = ctx.getSystemService(ActivityManager.class);
            if (am == null) {
                return;
            }
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(null, 0, 3);
            if (list == null || list.isEmpty()) {
                return;
            }
            ApplicationExitInfo info = list.get(0);
            int reason = info.getReason();
            if (reason != ApplicationExitInfo.REASON_CRASH
                    && reason != ApplicationExitInfo.REASON_CRASH_NATIVE
                    && reason != ApplicationExitInfo.REASON_ANR
                    && reason != ApplicationExitInfo.REASON_LOW_MEMORY) {
                return;
            }
            String body = "ApplicationExitInfo reason=" + reason
                    + " desc=" + info.getDescription()
                    + " ts=" + info.getTimestamp()
                    + " status=" + info.getStatus()
                    + "\n--- launch log tail ---\n" + safeLaunchTail();
            writePending(ctx, body);
        } catch (Throwable t) {
            Log.w(TAG, "exit info capture failed", t);
        }
    }

    static JSONObject parseError(Throwable error) {
        if (error == null) {
            return null;
        }
        String msg = error.getMessage();
        if (msg == null || msg.isEmpty()) {
            msg = error.getClass().getSimpleName();
        }
        if (msg.length() > 240) {
            msg = msg.substring(0, 240);
        }
        try {
            JSONObject out = new JSONObject().put("message", msg);
            Matcher path = PATH.matcher(msg);
            if (path.find()) {
                out.put("path", path.group(1));
            }
            Matcher st = STATUS.matcher(msg);
            if (st.find()) {
                out.put("status", Integer.parseInt(st.group(1)));
            }
            Matcher hash = HASH.matcher(msg);
            if (hash.find()) {
                out.put("hash", hash.group(1).toLowerCase(Locale.US));
            }
            try {
                String base = BuildConfig.SYNC_URL;
                if (base != null && !base.isEmpty()) {
                    out.put("host", URI.create(base).getHost());
                }
            } catch (RuntimeException ignored) {
            }
            return out;
        } catch (Exception e) {
            try {
                return new JSONObject().put("message", msg);
            } catch (JSONException ignored) {
                return null;
            }
        }
    }

    static int clamp(String all, int cursor) {
        return all == null || cursor < 0 || cursor > all.length() ? 0 : cursor;
    }

    static String next(String all, int cursor) {
        int from = clamp(all, cursor);
        if (all == null || from >= all.length()) {
            return "";
        }
        String rest = all.substring(from);
        if (rest.length() <= MAX_CHARS) {
            return rest;
        }
        int cut = rest.lastIndexOf('\n', MAX_CHARS);
        return rest.substring(0, cut > 0 ? cut + 1 : MAX_CHARS);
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
        String crash = readPending(app);
        if (crash != null && !crash.isEmpty()) {
            ok = postBody(client, config, "crash", launch, crash);
            if (ok) {
                clearPending(app);
            }
        }
        String all = LaunchLog.all();
        int cursor = clamp(all, DiagnosticsPrefs.cursor(app));
        String batch = next(all, cursor);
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
            boolean sent = client.postDiag(envelope(config, phase).put("launch_id", launch).put("body", body));
            if (sent && app != null) {
                DiagnosticsPrefs.markSent(app);
            }
            return sent;
        } catch (Exception e) {
            Log.w(TAG, "post " + phase + " failed", e);
            return false;
        }
    }

    private static JSONObject envelope(SyncConfig config, String phase) throws JSONException {
        return new JSONObject()
                .put("device_id", config.deviceId())
                .put("app_version", BuildConfig.VERSION_CODE)
                .put("launch_id", LaunchLog.launchNumber())
                .put("phase", phase);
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

    private static File pendingFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), PENDING);
    }

    private static String readPending(Context ctx) {
        File f = pendingFile(ctx);
        if (!f.isFile()) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(f.toPath());
            String s = new String(bytes, StandardCharsets.UTF_8);
            return s.length() > TAIL_CHARS + STACK_CHARS ? s.substring(0, TAIL_CHARS + STACK_CHARS) : s;
        } catch (IOException e) {
            return null;
        }
    }

    private static void clearPending(Context ctx) {
        //noinspection ResultOfMethodCallIgnored
        pendingFile(ctx).delete();
    }

    private static String safeLaunchTail() {
        try {
            String all = LaunchLog.all();
            if (all.length() <= TAIL_CHARS) {
                return all;
            }
            return all.substring(all.length() - TAIL_CHARS);
        } catch (Throwable t) {
            return "(launch log unavailable)";
        }
    }

    private static void writePending(Context ctx, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(pendingFile(ctx))) {
            out.write(bytes);
            out.getFD().sync();
        }
    }

    private static void writeMinimal(Context ctx) {
        try (FileOutputStream out = new FileOutputStream(pendingFile(ctx))) {
            out.write(OOM_FALLBACK);
            out.getFD().sync();
        } catch (Throwable ignored) {
            // last resort — process is dying
        }
    }
}
