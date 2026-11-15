package com.zetteldraw.penpoc;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Offline queue for Settings → Message Elton (`POST /sync/device-log`, kind=note). */
public final class EltonNotes {
    private static final Object lock = new Object();

    private EltonNotes() {
    }

    public static boolean enqueue(Context context, String text) {
        String body = text == null ? "" : text.trim();
        if (body.isEmpty()) {
            return false;
        }
        synchronized (lock) {
            try (FileOutputStream out = new FileOutputStream(file(context), true)) {
                out.write((encode(body) + '\n').getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                LaunchLog.mark("elton note queue failed: " + e.getMessage());
                return false;
            }
        }
        LaunchLog.mark("elton note queued (" + body.length() + " chars)");
        return true;
    }

    public static List<String> pending(Context context) {
        synchronized (lock) {
            File file = file(context);
            if (!file.isFile() || file.length() == 0) {
                return Collections.emptyList();
            }
            try {
                ArrayList<String> out = new ArrayList<>();
                for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                    if (!line.isEmpty()) {
                        out.add(decode(line));
                    }
                }
                return out;
            } catch (IOException e) {
                LaunchLog.mark("elton note read failed: " + e.getMessage());
                return Collections.emptyList();
            }
        }
    }

    public static void clear(Context context) {
        synchronized (lock) {
            File file = file(context);
            if (file.isFile() && !file.delete()) {
                LaunchLog.mark("elton note clear failed");
            }
        }
    }

    static String encode(String body) {
        return body.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "");
    }

    static String decode(String line) {
        StringBuilder out = new StringBuilder(line.length());
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) {
                char n = line.charAt(++i);
                out.append(n == 'n' ? '\n' : n);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), "elton-notes-pending.txt");
    }
}
