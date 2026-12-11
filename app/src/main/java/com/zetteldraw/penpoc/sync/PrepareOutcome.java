package com.zetteldraw.penpoc.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.format.DateUtils;

import com.zetteldraw.penpoc.R;

/**
 * Last Prepare-transfer outcome for Settings. Progress still uses the same
 * status line; this only persists success/failure after the pass finishes.
 * Does not touch ink storage or sync — callers clear success when the device
 * is no longer prepared (e.g. new outbox after prepare).
 */
public final class PrepareOutcome {
    private static final String PREFS = "prepare_outcome";
    private static final String KEY_OK = "ok";
    private static final String KEY_AT = "at";
    private static final String KEY_GEN = "outbox_gen";
    private static final String KEY_DETAIL = "detail";

    private PrepareOutcome() {
    }

    /**
     * @param outboxGen {@code max(queued_at)} at prepare finish (0 when drained)
     */
    public static void markSuccess(Context context, long atMs, long outboxGen) {
        prefs(context).edit()
                .putBoolean(KEY_OK, true)
                .putLong(KEY_AT, atMs)
                .putLong(KEY_GEN, outboxGen)
                .remove(KEY_DETAIL)
                .commit();
    }

    public static void markFailure(Context context, long atMs, String detail) {
        prefs(context).edit()
                .putBoolean(KEY_OK, false)
                .putLong(KEY_AT, atMs)
                .remove(KEY_GEN)
                .putString(KEY_DETAIL, detail == null ? "" : detail)
                .commit();
    }

    public static void clear(Context context) {
        prefs(context).edit().clear().commit();
    }

    /**
     * Settings status-line copy, or {@code null} when nothing to show.
     * Success clears when outbox gains a row newer than the prepare watermark
     * (e.g. new ink) or {@code writerOk} is false; failures stay until overwritten.
     */
    public static String line(Context context, long maxOutboxQueuedAt, boolean writerOk) {
        SharedPreferences p = prefs(context);
        if (!p.contains(KEY_AT)) {
            return null;
        }
        boolean ok = p.getBoolean(KEY_OK, false);
        long at = p.getLong(KEY_AT, 0L);
        if (ok && (!writerOk || maxOutboxQueuedAt > p.getLong(KEY_GEN, 0L))) {
            clear(context);
            return null;
        }
        if (ok) {
            CharSequence when = DateUtils.getRelativeTimeSpanString(
                    at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS);
            return context.getString(R.string.settings_prepare_ready, when);
        }
        String detail = p.getString(KEY_DETAIL, "");
        if (detail == null || detail.isEmpty()) {
            return context.getString(R.string.settings_prepare_transfer_failed);
        }
        return detail;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
