package com.zetteldraw.penpoc.sync;

import android.content.Context;

/** Web build: no diagnostics upload. */
public final class DiagnosticsUploader {
    public static boolean streaming() { return false; }
    public static Context appContext() { return null; }
    public static void schedule(Context ctx) {}
    public static void kick(Context ctx) {}
}
