package com.zetteldraw.penpoc.sync;

import android.content.Context;

import com.zetteldraw.penpoc.R;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;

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
            if (isNoNetwork(error)) {
                return context.getString(R.string.settings_prepare_unreachable);
            }
            if (isBlobUploadFailure(msg)) {
                return context.getString(R.string.settings_prepare_upload_failed);
            }
            // Server BadRequest body.message (multi-word human copy).
            if (isPlainServerMessage(msg)) {
                return msg;
            }
            // Timeouts, 4xx/5xx wrappers, TLS — not "couldn't reach".
            return context.getString(R.string.settings_prepare_server_error);
        }
        return context.getString(R.string.settings_prepare_transfer_failed);
    }

    /** One-line Launch log detail (class + message); UI still uses {@link #prepareFailure}. */
    public static String prepareFailureDetail(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        String msg = error.getMessage();
        String kind = error.getClass().getSimpleName();
        if (msg == null || msg.isEmpty()) {
            return kind;
        }
        return kind + ": " + msg;
    }

    /** PUT /sync/blob transport noise → plain upload copy. */
    static boolean isBlobUploadFailure(String msg) {
        return msg.contains("PUT /sync/blob/")
                || msg.contains("missing blob file")
                || msg.contains("blob too large")
                || msg.contains("blob hash changed while uploading");
    }

    /** Server BadRequest already wrote human copy (not METHOD path → code / one-word noise). */
    static boolean isPlainServerMessage(String msg) {
        if (msg.indexOf(' ') < 0) {
            return false;
        }
        if (msg.contains(" -> ")
                || msg.startsWith("GET ")
                || msg.startsWith("PUT ")
                || msg.startsWith("POST ")
                || msg.contains("bad JSON")
                || msg.contains("blob hash")
                || msg.contains("downloaded blob")) {
            return false;
        }
        return true;
    }

    static boolean isNoNetwork(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException
                    || t instanceof ConnectException
                    || t instanceof NoRouteToHostException) {
                return true;
            }
            String m = t.getMessage();
            if (m == null) {
                continue;
            }
            String lower = m.toLowerCase();
            if (lower.contains("unable to resolve host")
                    || lower.contains("network is unreachable")
                    || lower.contains("failed to connect")
                    || lower.contains("connection refused")
                    || lower.contains("cleartext communication")
                    || lower.contains("no address associated")) {
                return true;
            }
        }
        return false;
    }
}
