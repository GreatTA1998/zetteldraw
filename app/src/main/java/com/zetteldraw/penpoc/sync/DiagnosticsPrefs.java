package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Settings → Send diagnostics checkbox. Remembered once set.
 * An unset box streams only on Elton's own Google account, so a fresh
 * install of his Boox still uploads. Every other account stays off until
 * they turn it on. Unmetered Wi-Fi is still required before any post.
 */
public final class DiagnosticsPrefs {
    /** Elton's Google subject. Not a default for anyone else. */
    private static final String OWNER_SUB = "107887656487385459243";

    private DiagnosticsPrefs() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("zd_diagnostics", Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (!p.contains("enabled")) {
            return OWNER_SUB.equals(SyncConfig.load(ctx).googleSub());
        }
        return p.getBoolean("enabled", false);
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
