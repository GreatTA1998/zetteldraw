package com.zetteldraw.penpoc.sync;

import android.content.Context;

import com.zetteldraw.penpoc.R;

import java.io.IOException;

/**
 * User-facing sync/Prepare copy. Internals ({@code server schema N}, stack traces)
 * stay in {@link com.zetteldraw.penpoc.LaunchLog} / logcat — never in Settings or snackbars.
 */
public final class SyncUserCopy {
    private SyncUserCopy() {
    }

    /** Map a Prepare-transfer failure to plain language. */
    public static String prepareFailure(Context context, Throwable error) {
        if (error instanceof SyncClient.SchemaMismatch) {
            // Only reached when SyncSchemaCompat rejects the gap (true incompatibility).
            return context.getString(R.string.settings_prepare_update_needed);
        }
        if (error instanceof SyncClient.SessionExpired) {
            return context.getString(R.string.settings_sign_in_expired);
        }
        if (error instanceof SyncClient.NotLiveWriter) {
            return context.getString(R.string.settings_not_live_writer);
        }
        if (error instanceof IOException) {
            String msg = error.getMessage() == null ? "" : error.getMessage();
            // SyncEngine outbox drain — already plain language.
            if (msg.contains("waiting") || msg.contains("caught up")) {
                return msg;
            }
            return context.getString(R.string.settings_prepare_unreachable);
        }
        return context.getString(R.string.settings_prepare_transfer_failed);
    }
}
