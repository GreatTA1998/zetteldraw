package com.zetteldraw.penpoc.pagerecord;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/**
 * All recording outputs live under {@code filesDir/page-record/}. Never writes
 * beside ink ({@code files/ink}), Room, or sync bags.
 */
public final class PageRecordPaths {
    public static final String ROOT_NAME = "page-record";

    private PageRecordPaths() {
    }

    public static File root(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), ROOT_NAME);
    }

    /** Create {@code filesDir/page-record/<sessionId>/}. */
    public static File sessionDir(Context context, String sessionId) throws IOException {
        if (sessionId == null || sessionId.isEmpty() || sessionId.indexOf('/') >= 0
                || sessionId.indexOf('\\') >= 0 || sessionId.contains("..")) {
            throw new IOException("bad session id");
        }
        File dir = new File(root(context), sessionId);
        ensureUnderRoot(root(context), dir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("mkdir page-record session");
        }
        return dir;
    }

    /**
     * Hard guard: {@code file} must resolve under {@code root}. Used before every
     * write so a bad path cannot escape into ink/sync storage.
     */
    public static void ensureUnderRoot(File root, File file) throws IOException {
        File canonRoot = root.getCanonicalFile();
        File canon = file.getCanonicalFile();
        String prefix = canonRoot.getPath();
        if (!prefix.endsWith(File.separator)) {
            prefix = prefix + File.separator;
        }
        String path = canon.getPath();
        if (!path.equals(canonRoot.getPath()) && !path.startsWith(prefix)) {
            throw new IOException("page-record path escape: " + path);
        }
    }

    public static boolean isUnderRoot(File root, File file) {
        try {
            ensureUnderRoot(root, file);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
