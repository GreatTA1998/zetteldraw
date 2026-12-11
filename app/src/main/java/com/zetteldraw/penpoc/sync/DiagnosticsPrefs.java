package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.content.SharedPreferences;

/** Settings → Send diagnostics (default on). */
public final class DiagnosticsPrefs {
    private static final String PREFS = "zd_diagnostics";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAST_UPLOAD = "last_upload_at";
    private static final String KEY_UPLOADED_LAUNCH = "uploaded_launch";

    private DiagnosticsPrefs() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    public static long lastUploadAt(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_UPLOAD, 0L);
    }

    static void markUploaded(Context ctx, int launchId) {
        prefs(ctx).edit()
                .putLong(KEY_LAST_UPLOAD, System.currentTimeMillis())
                .putInt(KEY_UPLOADED_LAUNCH, launchId)
                .apply();
    }

    static boolean launchAlreadyUploaded(Context ctx, int launchId) {
        return prefs(ctx).getInt(KEY_UPLOADED_LAUNCH, -1) == launchId;
    }
}
