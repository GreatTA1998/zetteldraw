package com.zetteldraw.penpoc;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Tiny always-on report of the last open/move heal (quarantined sheets/pages).
 * Survives across launches next to {@link LaunchLog}; Settings can show/export it.
 */
public final class CrashStateReport {
    public static final String FILE_NAME = "crash-state.txt";
    private static final String TAG = "zd-crash-state";
    private static final Object lock = new Object();
    private static volatile String last;

    private CrashStateReport() {
    }

    /** Last in-memory report this process, or null. */
    public static String last() {
        return last;
    }

    public static void clear(File root) {
        synchronized (lock) {
            last = null;
            File file = file(root);
            if (file != null) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    public static String read(File root) {
        synchronized (lock) {
            if (last != null) {
                return last;
            }
        }
        File file = file(root);
        if (file == null || !file.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 64_000)];
            int n = in.read(buf);
            return n <= 0 ? null : new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Records one heal event; keeps only the newest report on disk. */
    public static void record(File root, String body) {
        if (body == null || body.isEmpty()) {
            return;
        }
        String stamped = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date())
                + "\n" + body.trim() + "\n";
        synchronized (lock) {
            last = stamped;
            File file = file(root);
            if (file == null) {
                return;
            }
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(stamped.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Log.w(TAG, "crash-state write failed", e);
            }
        }
        LaunchLog.mark("crash-state: " + body.trim().replace('\n', ' '));
    }

    private static File file(File root) {
        return root == null ? null : new File(root, FILE_NAME);
    }
}
