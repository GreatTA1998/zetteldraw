package com.zetteldraw.penpoc.sync;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.zetteldraw.penpoc.LaunchLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Persists crash / kill breadcrumbs for the next launch to upload via
 * {@link DiagnosticsUploader}. OOM path avoids large allocations.
 */
public final class CrashArchive {
    private static final String TAG = "zd-crash";
    static final String PENDING = "crash-pending.txt";
    private static final int TAIL_CHARS = 12_000;
    private static final int STACK_CHARS = 8_000;
    /** Pre-sized OOM fallback — no StringBuilder growth. */
    private static final byte[] OOM_FALLBACK =
            "FATAL OutOfMemoryError (minimal record)\n".getBytes(StandardCharsets.UTF_8);

    private CrashArchive() {
    }

    static File pendingFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), PENDING);
    }

    /** UncaughtExceptionHandler: write stack + launch-log tail. */
    public static void recordThrowable(Context ctx, Thread thread, Throwable e) {
        try {
            String name = thread == null ? "?" : thread.getName();
            String stack = Log.getStackTraceString(e);
            if (stack.length() > STACK_CHARS) {
                stack = stack.substring(0, STACK_CHARS);
            }
            String tail = safeLaunchTail();
            String body = "thread=" + name + "\n" + stack + "\n--- launch log tail ---\n" + tail;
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

    static String readPending(Context ctx) {
        File f = pendingFile(ctx);
        if (!f.isFile()) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(f.toPath());
            String s = new String(bytes, StandardCharsets.UTF_8);
            return s.length() > TAIL_CHARS + STACK_CHARS
                    ? s.substring(0, TAIL_CHARS + STACK_CHARS)
                    : s;
        } catch (IOException e) {
            return null;
        }
    }

    static void clearPending(Context ctx) {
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
        File f = pendingFile(ctx);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream out = new FileOutputStream(f)) {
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
