package com.zetteldraw.penpoc.sync;

import android.content.Context;

import com.zetteldraw.penpoc.R;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * User-facing sync/Prepare/restore copy. Internals ({@code server schema N}, stack traces)
 * stay in {@link com.zetteldraw.penpoc.LaunchLog} / logcat — never in Settings or snackbars.
 */
public final class SyncUserCopy {
    private SyncUserCopy() {
    }

    static String hhmm(long atMs) {
        if (atMs <= 0L) {
            return "--:--";
        }
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(atMs));
    }

    /** Persistent SoT banner. Live writer vs frozen non-writer. */
    public static String sotBanner(Context context, boolean live, String label, long since) {
        String time = hhmm(since);
        if (live) {
            return context.getString(R.string.sot_this_device, time);
        }
        String name = label == null || label.isEmpty()
                ? context.getString(R.string.sot_unknown_device) : label;
        return context.getString(R.string.sot_not_live, name, time);
    }

    /** Map a Prepare-transfer failure to plain language. */
    public static String prepareFailure(Context context, Throwable error) {
        if (error instanceof SyncClient.SchemaMismatch) {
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
            if (msg.contains("waiting") || msg.contains("caught up")) {
                return msg;
            }
            if (isNoNetwork(error)) {
                return context.getString(R.string.settings_prepare_unreachable);
            }
            if (isBlobUploadFailure(msg)) {
                return context.getString(R.string.settings_prepare_upload_failed);
            }
            if (isPlainServerMessage(msg)) {
                return msg;
            }
            return context.getString(R.string.settings_prepare_server_error);
        }
        return context.getString(R.string.settings_prepare_transfer_failed);
    }

    /** Plain restore/sign-in-existing-account failure (chip + panel). */
    public static String restoreFailure(Context context, Throwable error) {
        if (error instanceof SyncClient.SessionExpired) {
            return context.getString(R.string.settings_sign_in_expired);
        }
        if (error instanceof SyncClient.NotLiveWriter) {
            return restoreWriterBlock(context, ((SyncClient.NotLiveWriter) error).serverMessage);
        }
        if (error instanceof SyncClient.SchemaMismatch) {
            return context.getString(R.string.settings_prepare_update_needed);
        }
        if (error instanceof SocketTimeoutException || isTimeout(error)) {
            return context.getString(R.string.settings_restore_timeout);
        }
        if (error instanceof IOException) {
            String msg = error.getMessage() == null ? "" : error.getMessage();
            if (isNoNetwork(error)) {
                return context.getString(R.string.settings_prepare_unreachable);
            }
            if (msg.contains("downloaded blob hash mismatch") || msg.contains("blob hash mismatch")) {
                return context.getString(R.string.settings_restore_blob_mismatch);
            }
            if (msg.contains("GET /sync/blob/") || msg.contains("missing ink blob")) {
                return context.getString(R.string.settings_restore_blob_http);
            }
            if (isPlainServerMessage(msg)) {
                return msg;
            }
            return context.getString(R.string.settings_prepare_server_error);
        }
        return context.getString(R.string.settings_restore_failed, "try again");
    }

    public static String restoreWriterBlock(Context context, String serverMessage) {
        String m = serverMessage == null ? "" : serverMessage;
        if (m.toLowerCase().contains("hand off") || m.toLowerCase().contains("live writer")) {
            return context.getString(R.string.settings_restore_need_handoff);
        }
        return context.getString(R.string.settings_not_live_writer);
    }

    /** One “what to do next” line under a restore failure. Never suggests wipe/clear. */
    public static String restoreNextStep(Context context, Throwable error) {
        if (error instanceof SyncClient.SessionExpired) {
            return context.getString(R.string.settings_restore_next_auth);
        }
        if (error instanceof SyncClient.NotLiveWriter) {
            return context.getString(R.string.settings_restore_next_handoff);
        }
        if (error instanceof IOException) {
            String msg = error.getMessage() == null ? "" : error.getMessage();
            if (isNoNetwork(error) || isTimeout(error)) {
                return context.getString(R.string.settings_restore_next_network);
            }
            if (msg.contains("blob") || msg.contains("ink")) {
                return context.getString(R.string.settings_restore_next_blob);
            }
        }
        return context.getString(R.string.settings_restore_next_server);
    }

    public static String restoreNextStepForBlock(Context context) {
        return context.getString(R.string.settings_restore_next_handoff);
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

    static boolean isTimeout(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && m.toLowerCase().contains("timeout")) {
                return true;
            }
        }
        return false;
    }
}
