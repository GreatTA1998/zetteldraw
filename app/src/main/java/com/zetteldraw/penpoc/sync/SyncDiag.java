package com.zetteldraw.penpoc.sync;

import android.os.SystemClock;
import android.util.Log;

import com.zetteldraw.penpoc.BuildConfig;
import com.zetteldraw.penpoc.LaunchLog;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort POST /sync/diag breadcrumbs during restore/sync.
 * Never blocks or fails the caller; never sends ink bytes or tokens.
 */
public final class SyncDiag {
    private static final String TAG = "zd-diag";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zd-sync-diag");
        t.setDaemon(true);
        return t;
    });
    private static final Pattern STATUS = Pattern.compile("->\\s*(\\d{3})\\b");
    private static final Pattern HASH = Pattern.compile("\\b([0-9a-f]{64})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH = Pattern.compile("(/sync/[A-Za-z0-9_./-]*)");

    private final SyncClient client;
    private final SyncConfig config;
    private final long startedAt = SystemClock.uptimeMillis();

    public SyncDiag(SyncClient client, SyncConfig config) {
        this.client = client;
        this.config = config;
    }

    public void phase(String phase) {
        post(phase, null, null, null);
    }

    public void phase(String phase, JSONObject counts) {
        post(phase, null, counts, null);
    }

    public void fail(String phase, Throwable error, JSONObject counts) {
        post(phase, error, counts, null);
    }

    public void done(String phase, JSONObject counts, Long bytes) {
        post(phase, null, counts, bytes);
    }

    private void post(String phase, Throwable error, JSONObject counts, Long bytes) {
        if (!DiagnosticsUploader.streaming() || config == null || config.accessToken().isEmpty()) {
            return;
        }
        final String p = phase == null ? "" : phase.trim();
        if (p.isEmpty()) {
            return;
        }
        IO.execute(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("device_id", config.deviceId())
                        .put("app_version", BuildConfig.VERSION_CODE)
                        .put("launch_id", LaunchLog.launchNumber())
                        .put("phase", p)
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
                if (client.postDiag(body) && DiagnosticsUploader.appContext() != null) {
                    DiagnosticsPrefs.markSent(DiagnosticsUploader.appContext());
                }
            } catch (JSONException | RuntimeException e) {
                Log.w(TAG, "diag skipped", e);
            }
        });
    }

    /** Extract host/path/status/hash/message from a sync IOException string. */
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
}
