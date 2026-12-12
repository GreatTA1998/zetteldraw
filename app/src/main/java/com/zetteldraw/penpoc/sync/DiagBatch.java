package com.zetteldraw.penpoc.sync;

/** Next unsent launch-log slice from a character cursor. Trim/rewrite resets to 0. */
final class DiagBatch {
    static final int MAX_CHARS = 48 * 1024;

    static int clamp(String all, int cursor) {
        if (all == null || cursor < 0 || cursor > all.length()) {
            return 0;
        }
        return cursor;
    }

    static String next(String all, int cursor) {
        int from = clamp(all, cursor);
        if (all == null || from >= all.length()) {
            return "";
        }
        String rest = all.substring(from);
        if (rest.length() <= MAX_CHARS) {
            return rest;
        }
        int cut = rest.lastIndexOf('\n', MAX_CHARS);
        return rest.substring(0, cut > 0 ? cut + 1 : MAX_CHARS);
    }
}
