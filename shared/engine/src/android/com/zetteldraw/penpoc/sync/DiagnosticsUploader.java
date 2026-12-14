package com.zetteldraw.penpoc.sync;

import android.content.Context;

import org.json.JSONObject;

/** Web build: diagnostics upload is a no-op. The Boox app owns the real path. */
public final class DiagnosticsUploader {
    public static boolean streaming() { return false; }
    public static void schedule(Context ctx) {}
    public static void kick(Context ctx) {}

    /** SyncEngine still constructs a run. Posts nothing. */
    public static final class Run {
        public Run(SyncClient client, SyncConfig config) {}
        public void phase(String phase) {}
        public void phase(String phase, JSONObject counts) {}
        public void fail(String phase, Throwable error, JSONObject counts) {}
        public void done(String phase, JSONObject counts, Long bytes) {}
    }
}
