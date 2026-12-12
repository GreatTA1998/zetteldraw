package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.content.SharedPreferences;

/** Settings → Send diagnostics checkbox. Default off; remembered. */
public final class DiagnosticsPrefs {
    private DiagnosticsPrefs() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("zd_diagnostics", Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context ctx) {
        return prefs(ctx).getBoolean("enabled", false);
    }

    public static void setEnabled(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean("enabled", on).apply();
        if (on) {
            DiagnosticsUploader.kick(ctx);
        }
    }

    static int cursor(Context ctx) {
        return prefs(ctx).getInt("cursor", 0);
    }

    static void setCursor(Context ctx, int cursor) {
        prefs(ctx).edit().putInt("cursor", Math.max(0, cursor)).apply();
    }

    static long lastSent(Context ctx) {
        return prefs(ctx).getLong("last_sent", 0L);
    }

    static void markSent(Context ctx) {
        prefs(ctx).edit().putLong("last_sent", System.currentTimeMillis()).apply();
    }
}
