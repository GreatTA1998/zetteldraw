package com.zetteldraw.penpoc.pagerecord;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Experimental page-video recording. Default {@code false} — default notebook
 * flows never see Record UI or run export work.
 */
public final class PageRecordPrefs {
    static final String PREFS = "page-record";
    static final String KEY_ENABLED = "experimental_enabled";

    private PageRecordPrefs() {
    }

    public static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
