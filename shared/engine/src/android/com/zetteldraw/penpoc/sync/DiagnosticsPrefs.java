package com.zetteldraw.penpoc.sync;

import android.content.Context;

/** Web build: no diagnostics upload. */
public final class DiagnosticsPrefs {
    public static boolean enabled(Context ctx) { return false; }
    public static void markSent(Context ctx) {}
}
