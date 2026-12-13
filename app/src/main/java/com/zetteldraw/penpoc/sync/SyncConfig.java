package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.content.SharedPreferences;

import com.zetteldraw.penpoc.BuildConfig;

import java.util.UUID;

/**
 * Sync URL, Google access token (or legacy device token), and account prefs.
 * Empty URL or sync-off means no network writes. Values in SharedPreferences
 * override build-time defaults from {@code -Pzetteldraw.syncUrl} / token / Google client id.
 */
public record SyncConfig(
        String serverUrl,
        /** Legacy DEVICE_TOKENS bearer; used only when {@link #accessToken} is empty. */
        String deviceToken,
        /** Bearer from {@code POST /auth/google} (preferred). */
        String accessToken,
        String googleEmail,
        String googleSub,
        /** User toggle: sync when signed in. */
        boolean syncOn,
        String deviceId) {
    private static final String PREFS = "zetteldraw_sync";
    private static final String KEY_URL = "server_url";
    private static final String KEY_TOKEN = "device_token";
    private static final String KEY_ACCESS = "access_token";
    private static final String KEY_EMAIL = "google_email";
    private static final String KEY_SUB = "google_sub";
    private static final String KEY_SYNC_ON = "sync_on";
    private static final String KEY_DEVICE = "device_id";
    private static final String KEY_WRITER_BLOCK = "writer_block_msg";
    private static final String KEY_NESTING_REPAIR_CODE = "nesting_repair_code";
    private static final String KEY_LAST_COMPACT = "last_compact_at";
    private static final String KEY_SESSION_EXPIRED = "session_expired";
    private static final String KEY_LAST_RESTORE_AT = "last_restore_at";
    private static final String KEY_LAST_RESTORE_NOTEBOOKS = "last_restore_notebooks";
    private static final String KEY_LAST_RESTORE_PAGES = "last_restore_pages";
    private static final String KEY_SOT_LABEL = "sot_label";
    private static final String KEY_SOT_SINCE = "sot_since";
    public SyncConfig {
        serverUrl = trimSlash(serverUrl);
        deviceToken = deviceToken == null ? "" : deviceToken;
        accessToken = accessToken == null ? "" : accessToken;
        googleEmail = googleEmail == null ? "" : googleEmail;
        googleSub = googleSub == null ? "" : googleSub;
    }

    /** Test / legacy helper: device-token sync with sync on when URL+token are set. */
    public SyncConfig(String serverUrl, String deviceToken, String deviceId) {
        this(
                serverUrl,
                deviceToken,
                "",
                "",
                "",
                serverUrl != null && !serverUrl.isEmpty() && deviceToken != null && !deviceToken.isEmpty(),
                deviceId);
    }

    public boolean hasGoogleAccount() {
        return !googleSub.isEmpty() || !googleEmail.isEmpty();
    }

    /** Bearer sent on /sync and /auth. Prefer the Google access token. */
    public String bearerToken() {
        if (!accessToken.isEmpty()) {
            return accessToken;
        }
        return deviceToken;
    }

    public boolean enabled() {
        return !serverUrl.isEmpty() && syncOn && !bearerToken().isEmpty();
    }

    public static SyncConfig load(Context context) {
        SharedPreferences prefs = prefs(context);
        String deviceId = prefs.getString(KEY_DEVICE, null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            prefs.edit().putString(KEY_DEVICE, deviceId).apply();
        }
        boolean defaultSyncOn = !BuildConfig.SYNC_URL.isEmpty() && !BuildConfig.SYNC_TOKEN.isEmpty();
        return new SyncConfig(
                prefs.getString(KEY_URL, BuildConfig.SYNC_URL),
                prefs.getString(KEY_TOKEN, BuildConfig.SYNC_TOKEN),
                prefs.getString(KEY_ACCESS, ""),
                prefs.getString(KEY_EMAIL, ""),
                prefs.getString(KEY_SUB, ""),
                prefs.contains(KEY_SYNC_ON) ? prefs.getBoolean(KEY_SYNC_ON, false) : defaultSyncOn,
                deviceId);
    }

    public static void saveGoogleSession(
            Context context,
            String serverUrl,
            String accessToken,
            String email,
            String sub,
            boolean syncOn) {
        SharedPreferences.Editor edit = prefs(context).edit();
        if (serverUrl != null) {
            edit.putString(KEY_URL, serverUrl);
        }
        edit.putString(KEY_ACCESS, accessToken == null ? "" : accessToken)
                .putString(KEY_EMAIL, email == null ? "" : email)
                .putString(KEY_SUB, sub == null ? "" : sub)
                .putBoolean(KEY_SYNC_ON, syncOn)
                // Stop using the baked shared device token once Google is in play.
                .putString(KEY_TOKEN, "")
                .remove(KEY_SESSION_EXPIRED);
        edit.apply();
        SyncScheduler.schedule(context);
    }

    /** True after a 401/403 that is not not_live_writer; Settings shows Sign-in CTA. */
    public static boolean sessionExpired(Context context) {
        return prefs(context).getBoolean(KEY_SESSION_EXPIRED, false);
    }

    public static void markSessionExpired(Context context) {
        prefs(context).edit().putBoolean(KEY_SESSION_EXPIRED, true).apply();
    }

    public static void clearSessionExpired(Context context) {
        prefs(context).edit().remove(KEY_SESSION_EXPIRED).apply();
    }

    public static void setSyncOn(Context context, boolean syncOn) {
        prefs(context).edit().putBoolean(KEY_SYNC_ON, syncOn).apply();
        SyncScheduler.schedule(context);
    }

    public static String writerBlockMessage(Context context) {
        return prefs(context).getString(KEY_WRITER_BLOCK, "");
    }

    public static void setWriterBlockMessage(Context context, String message) {
        prefs(context).edit().putString(KEY_WRITER_BLOCK, message == null ? "" : message).apply();
    }

    /** Persist lease snapshot. A non-empty writer block is the only frozen state. */
    public static void noteLease(Context context, boolean live, String block, String label, long since) {
        SharedPreferences.Editor edit = prefs(context).edit();
        edit.putString(KEY_WRITER_BLOCK, live ? "" : (block == null ? "" : block));
        if (label != null) {
            edit.putString(KEY_SOT_LABEL, label);
        }
        if (since > 0L) {
            edit.putLong(KEY_SOT_SINCE, since);
        }
        edit.apply();
    }

    public static boolean liveWriter(Context context) {
        return writerBlockMessage(context).isEmpty();
    }

    public static final String HANDOFF_READ_ONLY = "Hand-off in progress, read-only";
    public static final String HANDING_OFF = "Handing off... do not close";
    public static final String HANDOFF_COMPLETE =
            "Hand-off complete: your library is on the cloud (read-only here)";
    public static final String CLAIM_READY = "Cloud edits ready: Claim";

    /**
     * Apply a {@code GET /web/writer} answer. Freeze when the server names a
     * different device, when hand-off is open, when the cloud is the writer,
     * or when this device is sealed after Prepare. An empty device id leaves
     * the last known lease state alone.
     *
     * @return false when the answer was not explicit
     */
    public static boolean noteWriterAnswer(Context context, String thisDeviceId, String liveDeviceId,
                                           String label, long since) {
        return noteWriterAnswer(context, thisDeviceId, liveDeviceId, label, since, false, false, "");
    }

    public static boolean noteWriterAnswer(Context context, String thisDeviceId, String liveDeviceId,
                                           String label, long since, boolean handoffOpen,
                                           boolean prepared, String state) {
        if (thisDeviceId == null || thisDeviceId.isEmpty()
                || liveDeviceId == null || liveDeviceId.isEmpty()) {
            return false;
        }
        boolean open = handoffOpen || "handoff_open".equals(state);
        boolean cloud = "cloud".equals(liveDeviceId) || "cloud_live".equals(state);
        boolean sealed = open || prepared || cloud;
        boolean live = thisDeviceId.equals(liveDeviceId) && !sealed;
        String block = live ? "" : open ? CLAIM_READY
                : prepared ? HANDING_OFF
                : cloud ? HANDOFF_COMPLETE
                : "This device is not the live writer.";
        noteLease(context, live, block, label, since);
        return true;
    }

    /** Local seal immediately after Prepare succeeds, before the next lease poll. */
    public static void sealForHandoff(Context context) {
        noteLease(context, false, HANDING_OFF, sotLabel(context), sotSince(context));
    }

    public static String sotLabel(Context context) {
        return prefs(context).getString(KEY_SOT_LABEL, "");
    }

    public static long sotSince(Context context) {
        return prefs(context).getLong(KEY_SOT_SINCE, 0L);
    }

    public static boolean needsNestingRepair(Context context) {
        return prefs(context).getInt(KEY_NESTING_REPAIR_CODE, 0) < BuildConfig.VERSION_CODE;
    }

    public static void markNestingRepairDone(Context context) {
        prefs(context).edit().putInt(KEY_NESTING_REPAIR_CODE, BuildConfig.VERSION_CODE).apply();
    }

    public static long lastCompactBackupAt(Context context) {
        return prefs(context).getLong(KEY_LAST_COMPACT, 0L);
    }

    public static void markCompactBackupAt(Context context, long atMs) {
        if (atMs > 0) {
            prefs(context).edit().putLong(KEY_LAST_COMPACT, atMs).apply();
        }
    }

    /** Persist last successful cloud restore for Settings + chip. */
    public static void markRestoreComplete(Context context, int notebooks, int pages, long atMs) {
        prefs(context).edit()
                .putLong(KEY_LAST_RESTORE_AT, atMs)
                .putInt(KEY_LAST_RESTORE_NOTEBOOKS, Math.max(0, notebooks))
                .putInt(KEY_LAST_RESTORE_PAGES, Math.max(0, pages))
                .apply();
    }

    public static long lastRestoreAt(Context context) {
        return prefs(context).getLong(KEY_LAST_RESTORE_AT, 0L);
    }

    public static int lastRestoreNotebooks(Context context) {
        return prefs(context).getInt(KEY_LAST_RESTORE_NOTEBOOKS, 0);
    }

    public static int lastRestorePages(Context context) {
        return prefs(context).getInt(KEY_LAST_RESTORE_PAGES, 0);
    }

    public static void signOut(Context context) {
        prefs(context).edit()
                .putString(KEY_ACCESS, "")
                .putString(KEY_EMAIL, "")
                .putString(KEY_SUB, "")
                .putBoolean(KEY_SYNC_ON, false)
                .remove(KEY_WRITER_BLOCK)
                .remove(KEY_SESSION_EXPIRED)
                .remove(KEY_SOT_LABEL)
                .remove(KEY_SOT_SINCE)
                .apply();
        SyncScheduler.schedule(context);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String t = url.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }
}
