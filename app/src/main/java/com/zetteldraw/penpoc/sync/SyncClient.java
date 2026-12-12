package com.zetteldraw.penpoc.sync;

import com.zetteldraw.penpoc.LaunchLog;
import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.SyncStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;

/** Plain HttpURLConnection transport; Google {@code zd1.*} access token (or legacy device token). */
public final class SyncClient {
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    /** Long enough for a Render free instance to wake from sleep (~30-60 s) on the first request. */
    private static final int READ_TIMEOUT_MS = 90_000;
    /** Scratchpad primary is ~17 MiB; slow Wi‑Fi + cold Render needs headroom. */
    private static final int BLOB_READ_TIMEOUT_MS = 180_000;
    private static final int BLOB_GET_ATTEMPTS = 3;
    private static final int BLOB_PUT_ATTEMPTS = 3;

    private final SyncConfig config;
    /** Local Room / shared contract version. */
    private final int roomSchema;
    /** Dialect sent on the wire after {@link #negotiateSchema()}. */
    private int wireSchema;

    public SyncClient(SyncConfig config, int schemaVersion) {
        this.config = config;
        this.roomSchema = schemaVersion;
        this.wireSchema = schemaVersion;
    }

    /** Room schema this build was compiled for. */
    public int roomSchema() {
        return roomSchema;
    }

    /** Schema advertised on sync requests (may be negotiated down). */
    public int wireSchema() {
        return wireSchema;
    }

    /**
     * Probe {@code /healthz} and set the wire dialect. Throws
     * {@link SchemaMismatch} only when {@link SyncSchemaCompat} rejects the gap.
     */
    public void negotiateSchema() throws IOException {
        adoptWire(fetchServerSchema(), "healthz");
    }

    /**
     * Set {@link #wireSchema} from a known server dialect. Throws
     * {@link SchemaMismatch} when {@link SyncSchemaCompat} rejects the gap.
     *
     * @return true when the wire dialect changed (caller may retry a 409)
     */
    boolean adoptWire(int server, String via) throws SchemaMismatch {
        if (!SyncSchemaCompat.canSyncWith(roomSchema, server)) {
            throw new SchemaMismatch(server);
        }
        int wire = SyncSchemaCompat.wireSchema(roomSchema, server);
        if (wire == wireSchema) {
            return false;
        }
        wireSchema = wire;
        LaunchLog.mark("sync wire schema " + roomSchema + " → " + wire
                + " (server " + server + " via " + via + ")");
        return true;
    }

    /** Unauthenticated health probe — returns deployed {@code schema_version}. */
    int fetchServerSchema() throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(config.serverUrl() + "/healthz").openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            String text = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code < 200 || code >= 300) {
                throw new IOException("healthz -> " + code + ": " + text);
            }
            int server = new JSONObject(text).optInt("schema_version", -1);
            if (server < 1) {
                throw new IOException("healthz missing schema_version: " + text);
            }
            return server;
        } catch (JSONException e) {
            throw new IOException("bad healthz JSON", e);
        } finally {
            conn.disconnect();
        }
    }

    /** Server and client disagree on schema_version; retrying will not help. */
    public static final class SchemaMismatch extends IOException {
        public final int serverVersion;

        public SchemaMismatch(int serverVersion) {
            super("server schema " + serverVersion);
            this.serverVersion = serverVersion;
        }
    }

    /**
     * 401/403 that is not {@link NotLiveWriter}: Google session expired/invalid (or
     * legacy device token rejected after claim). Re-auth; do not wipe local data.
     */
    public static final class SessionExpired extends IOException {
        public SessionExpired() {
            super("Sign-in expired");
        }
    }

    /**
     * This Google account already has a live Boox writer (or Hand off is open for a
     * different device). Pull may still work; push is blocked until Prepare transfer
     * + web Hand off + claim.
     */
    public static final class NotLiveWriter extends IOException {
        public final String serverMessage;
        public final String sotLabel;
        public final long sotSince;

        NotLiveWriter(String serverMessage) {
            this(serverMessage, "", 0L);
        }

        NotLiveWriter(String serverMessage, String sotLabel, long sotSince) {
            super(serverMessage == null || serverMessage.isEmpty()
                    ? "not the live writer — Prepare transfer on the old Boox, then Hand off on the web"
                    : serverMessage);
            this.serverMessage = getMessage();
            this.sotLabel = sotLabel == null ? "" : sotLabel;
            this.sotSince = sotSince;
        }
    }

    /** Server seal rejected because one or more R2 ink blobs are missing despite matching DB metadata. */
    static final class MissingBlobs extends IOException {
        final java.util.List<String> hashes;

        MissingBlobs(String message, java.util.List<String> hashes) {
            super(message);
            this.hashes = hashes;
        }
    }

    JSONObject push(JSONObject body) throws IOException {
        return request("POST", "/sync/push", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Stream a large ink file as raw octets (no Base64). Server verifies sha256 == {@code hash}.
     * Used so Prepare transfer can push a 14MB+ Scratchpad without a ~75MB heap spike.
     */
    void putBlob(String hash, File file, String deviceId) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("missing blob file for " + hash);
        }
        IOException last = null;
        for (int attempt = 1; attempt <= BLOB_PUT_ATTEMPTS; attempt++) {
            try {
                putBlobOnce(hash, file, deviceId);
                return;
            } catch (SessionExpired | SchemaMismatch | NotLiveWriter e) {
                throw e;
            } catch (IOException e) {
                last = e;
                if (attempt == BLOB_PUT_ATTEMPTS || !retryableBlobPut(e)) {
                    break;
                }
                LaunchLog.mark("blob PUT retry " + attempt + "/" + BLOB_PUT_ATTEMPTS
                        + " " + hash.substring(0, 12) + ": " + e.getMessage());
                try {
                    Thread.sleep(1_000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("PUT /sync/blob/" + hash + " failed");
    }

    private void putBlobOnce(String hash, File file, String deviceId) throws IOException {
        String q = deviceId == null || deviceId.isEmpty()
                ? ""
                : "?device_id=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name());
        // Same headroom as GET — large Scratchpad upload on slow Wi‑Fi + cold Render.
        HttpURLConnection conn = open("PUT", "/sync/blob/" + hash + q, BLOB_READ_TIMEOUT_MS);
        try {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("X-Content-Sha256", hash);
            long length = file.length();
            if (length > Integer.MAX_VALUE) {
                throw new IOException("blob too large: " + length);
            }
            conn.setFixedLengthStreamingMode((int) length);
            try (OutputStream out = conn.getOutputStream()) {
                String actual = InkFileStore.copyAndSha256(file, out);
                if (!actual.equals(hash)) {
                    throw new IOException("blob hash changed while uploading " + hash);
                }
            }
            int code = conn.getResponseCode();
            String text = readChecked(conn, code);
            if (code == 404) {
                // Prod briefly lacked these routes when v69 shipped ahead of Render deploy.
                throw new IOException("Sync server updating — retry Prepare transfer in a minute.");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("PUT /sync/blob/" + hash + " -> " + code + ": " + text);
            }
        } finally {
            conn.disconnect();
        }
    }

    /** Timeouts / 5xx / reset — not hash mismatch or 4xx client errors. */
    private static boolean retryableBlobPut(IOException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("hash changed") || msg.contains("blob too large")) {
            return false;
        }
        if (msg.contains(" -> 4") && !msg.contains(" -> 408") && !msg.contains(" -> 429")) {
            return false;
        }
        return true;
    }

    /** Download a raw ink blob omitted from pull JSON (large notebook logs). */
    byte[] getBlob(String hash) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= BLOB_GET_ATTEMPTS; attempt++) {
            try {
                return getBlobOnce(hash);
            } catch (SessionExpired | SchemaMismatch e) {
                throw e;
            } catch (IOException e) {
                last = e;
                if (attempt == BLOB_GET_ATTEMPTS) {
                    break;
                }
                try {
                    Thread.sleep(1_000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("GET /sync/blob/" + hash + " failed");
    }

    private byte[] getBlobOnce(String hash) throws IOException {
        HttpURLConnection conn = open("GET", "/sync/blob/" + hash, BLOB_READ_TIMEOUT_MS);
        try {
            conn.setRequestProperty("Accept", "application/octet-stream");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String text = readChecked(conn, code);
                throw new IOException("GET /sync/blob/" + hash + " -> " + code + ": " + text);
            }
            byte[] bytes = readBytes(conn.getInputStream());
            String actual = InkFileStore.sha256(bytes);
            if (!actual.equals(hash)) {
                throw new IOException("downloaded blob hash mismatch for " + hash);
            }
            return bytes;
        } finally {
            conn.disconnect();
        }
    }

    /** Claim (or refresh) live-writer status. Always sends {@code synced_rev} for server-enforced pull-before-claim. */
    JSONObject claimWriter(String deviceId, String deviceLabel, long syncedRev) throws IOException {
        return claimWriter(deviceId, deviceLabel, syncedRev, null);
    }

    /**
     * {@code page_order: 1} is the capability a pre-converge APK omits.
     * {@code pageOrderRev} is sent only after §3.7 verify for that exact revision.
     */
    JSONObject claimWriter(String deviceId, String deviceLabel, long syncedRev, Long pageOrderRev)
            throws IOException {
        try {
            JSONObject body = new JSONObject()
                    .put("device_id", deviceId)
                    .put("device_label", deviceLabel == null ? "" : deviceLabel)
                    .put("synced_rev", Math.max(0L, syncedRev))
                    .put("page_order", 1);
            if (pageOrderRev != null) {
                body.put("page_order_rev", pageOrderRev.longValue());
            }
            return request("POST", "/sync/claim-writer", body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("/sync/claim-writer body", e);
        }
    }

    /** Current source-of-truth device (label + claimed_at). Fallback when claim response omits it. */
    public JSONObject writerStatus() throws IOException {
        return request("GET", "/web/writer", null);
    }

    /**
     * Live Boox: after outbox is empty, seal transfer prepared so web Hand off unlocks.
     *
     * @param heldLogs on-disk Ready logs (id + content hash) — Boox SoT for restore-critical
     */
    JSONObject prepareTransfer(String deviceId, String deviceLabel,
                               java.util.List<SyncStore.LiveLogEntry> heldLogs) throws IOException {
        try {
            org.json.JSONArray held = new org.json.JSONArray();
            if (heldLogs != null) {
                for (SyncStore.LiveLogEntry row : heldLogs) {
                    if (row == null || row.id() == null || row.inkHash() == null) continue;
                    held.put(new JSONObject().put("id", row.id()).put("ink_hash", row.inkHash()).put("ink_bytes", row.inkBytes()));
                }
            }
            JSONObject body = new JSONObject()
                    .put("device_id", deviceId)
                    .put("device_label", deviceLabel == null ? "" : deviceLabel)
                    .put("held_logs", held);
            return request("POST", "/sync/prepare-transfer", body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("/sync/prepare-transfer body", e);
        }
    }

    /**
     * Best-effort restore/sync / launch-log diag. Never throws. Caps body at 64 KiB.
     * Uses a short timeout so a hung diag never stalls WorkManager.
     * {@code true} when the Worker accepted the row (cursor may advance).
     */
    public boolean postDiag(JSONObject body) {
        if (body == null) {
            return false;
        }
        try {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 64 * 1024) {
                return false;
            }
            HttpURLConnection conn = open("POST", "/sync/diag", 8_000);
            try {
                conn.setConnectTimeout(5_000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
                int code = conn.getResponseCode();
                readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                return code >= 200 && code < 300;
            } finally {
                conn.disconnect();
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    JSONObject pull(long since, int limit) throws IOException {
        return request("GET", "/sync/pull?since=" + since + "&limit=" + limit
                + "&device_id=" + URLEncoder.encode(config.deviceId(), StandardCharsets.UTF_8.name()), null);
    }

    /** Live log heads (id/hash/bytes) for length reconcile after cursor catch-up. */
    JSONObject logHeads() throws IOException {
        return request("GET", "/sync/log-heads?device_id="
                + URLEncoder.encode(config.deviceId(), StandardCharsets.UTF_8.name()), null);
    }

    /** Best-effort: server stores the counts this install verified after restore. */
    void reportRestoreComplete(int notebooks, int pages, long completedAt) {
        try {
            JSONObject body = new JSONObject()
                    .put("device_id", config.deviceId())
                    .put("notebooks", notebooks)
                    .put("pages", pages)
                    .put("completed_at", completedAt);
            request("POST", "/sync/restore-complete", body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Old servers have no restore-complete route. Restore itself already finished.
        }
    }

    private JSONObject request(String method, String path, byte[] body) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = open(method, path, READ_TIMEOUT_MS);
            try {
                conn.setRequestProperty("Accept", "application/json");
                if (body != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setFixedLengthStreamingMode(body.length);
                    try (OutputStream out = conn.getOutputStream()) {
                        out.write(body);
                    }
                }
                int code = conn.getResponseCode();
                String text = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                // Deployed sync may still be 4 while Room is 5: adopt wire and retry once.
                if (code == 409 && attempt == 0 && adoptWireFrom409(text)) {
                    continue;
                }
                throwIfAuthOrSchema(code, text);
                if (code < 200 || code >= 300) {
                    String err = "";
                    String message = "";
                    java.util.ArrayList<String> missing = new java.util.ArrayList<>();
                    try {
                        JSONObject errBody = new JSONObject(text);
                        err = errBody.optString("error", "");
                        message = errBody.optString("message", "");
                        org.json.JSONArray arr = errBody.optJSONArray("missing_hashes");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                String h = arr.optString(i, "");
                                if (!h.isEmpty()) missing.add(h);
                            }
                        }
                    } catch (JSONException ignored) {
                    }
                    if ("missing_blobs".equals(err) || !missing.isEmpty()
                            || message.contains("Held ink not in cloud yet")
                            || message.contains("ink file(s) still missing")) {
                        throw new MissingBlobs(message.isEmpty() ? text : message, missing);
                    }
                    if (!message.isEmpty()) {
                        throw new IOException(message);
                    }
                    throw new IOException(method + " " + path + " -> " + code + ": " + text);
                }
                try {
                    return new JSONObject(text);
                } catch (JSONException e) {
                    throw new IOException("bad JSON from server", e);
                }
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException(method + " " + path + " failed");
    }

    /** 409 body → adopt compatible wire dialect; false = hard {@link SchemaMismatch}. */
    private boolean adoptWireFrom409(String text) throws SchemaMismatch {
        int server = -1;
        try {
            server = new JSONObject(text == null ? "" : text).optInt("server_schema", -1);
        } catch (JSONException ignored) {
        }
        if (server < 1) {
            return false;
        }
        return adoptWire(server, "409");
    }

    /** One bearer + schema connection spine for JSON and blob transport. */
    private HttpURLConnection open(String method, String path, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(config.serverUrl() + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Authorization", "Bearer " + config.bearerToken());
        conn.setRequestProperty(SyncProtocol.SCHEMA_HEADER, String.valueOf(wireSchema));
        return conn;
    }

    /** Drain body, then throw on 401/403/409 before the caller interprets status. */
    private static String readChecked(HttpURLConnection conn, int code) throws IOException {
        String text = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        throwIfAuthOrSchema(code, text);
        return text;
    }

    /**
     * Package-visible for unit tests: map HTTP status + body to
     * {@link NotLiveWriter}, {@link SessionExpired}, or {@link SchemaMismatch}.
     */
    static void throwIfAuthOrSchema(int code, String text) throws IOException {
        if (code == 401 || code == 403) {
            String err = "";
            String message = "";
            String sotLabel = "";
            long sotSince = 0L;
            try {
                JSONObject errBody = new JSONObject(text == null ? "" : text);
                err = errBody.optString("error", "");
                message = errBody.optString("message", "");
                sotLabel = errBody.optString("sot_label", "");
                sotSince = errBody.optLong("sot_since", 0L);
            } catch (JSONException ignored) {
            }
            if ("not_live_writer".equals(err)) {
                throw new NotLiveWriter(message, sotLabel, sotSince);
            }
            throw new SessionExpired();
        }
        if (code == 409) {
            int server = -1;
            try {
                server = new JSONObject(text == null ? "" : text).optInt("server_schema", -1);
            } catch (JSONException ignored) {
            }
            throw new SchemaMismatch(server);
        }
    }

    /** Drains a response body (null when there is none) as UTF-8; shared with GoogleAuth and CloudBackup. */
    static String readAll(InputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8.name());
    }

    /** Shared octet drain for blob GET and error/JSON bodies. */
    private static byte[] readBytes(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = stream.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
