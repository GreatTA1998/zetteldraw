package com.zetteldraw.penpoc.sync;

import com.zetteldraw.penpoc.data.InkCompaction;
import com.zetteldraw.penpoc.data.InkFileStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Compact &amp; back-up uploads go to the backup drop box — a Cloudflare Worker
 * in front of the private R2 backup bucket ({@code workers/backup-dropbox}) —
 * never through the sync server. The APK carries no secret: it fetches
 * {@code BASE/backup.json} ({@code {"uploadUrl": "…", "token": "…"}}) at run
 * time, so a rotation needs no new APK. The box is PUT-only and create-only,
 * and R2 verifies each body against the sha256 the app sends: the echoed key
 * is proof the exact bytes landed. Nothing in the app can read, list,
 * overwrite or delete a backup.
 */
public final class CloudBackup implements InkCompaction.Uploader {
    /** Intended production host after NS cutover: {@code https://backup.zetteldraw.com}. */
    static final String BASE = "https://zetteldraw-backup.eltonlin1998.workers.dev";

    private final String uploadUrl;
    private final String token;

    CloudBackup(String uploadUrl, String token) {
        this.uploadUrl = uploadUrl;
        this.token = token;
    }

    /** Null when the drop box has not been set up yet (404 / no token). */
    public static CloudBackup load() throws IOException {
        HttpURLConnection conn = open(new URL(BASE + "/backup.json"), "GET");
        try {
            int code = conn.getResponseCode();
            if (code == 404) {
                return null;
            }
            String text = readBody(conn, code);
            if (code != 200) {
                throw new IOException("backup config -> " + code + ": " + text);
            }
            JSONObject json = new JSONObject(text);
            String token = json.optString("token", "");
            String url = json.optString("uploadUrl", BASE + "/");
            return token.isEmpty() ? null : new CloudBackup(url, token);
        } catch (JSONException e) {
            throw new IOException("bad backup config", e);
        } finally {
            conn.disconnect();
        }
    }

    @Override
    public void upload(String name, byte[] bytes, String sha256) throws IOException {
        put(name, bytes.length, sha256, out -> out.write(bytes));
    }

    @Override
    public void uploadFile(String name, File file, String sha256) throws IOException {
        put(name, file.length(), sha256, out -> {
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new FileInputStream(file)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                }
            }
        });
    }

    private void put(String name, long length, String sha256, InkFileStore.StreamWriter body)
            throws IOException {
        HttpURLConnection conn = open(new URL(uploadUrl + name), "PUT");
        try {
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("x-zd-sha256", sha256);
            conn.setRequestProperty("Content-Type",
                    name.endsWith(".json") ? "application/json" : "application/octet-stream");
            conn.setFixedLengthStreamingMode((int) length);
            try (OutputStream out = conn.getOutputStream()) {
                body.writeTo(out);
            }
            int code = conn.getResponseCode();
            String text = readBody(conn, code);
            boolean echoed = false;
            try {
                JSONObject stored = new JSONObject(text);
                echoed = name.equals(stored.optString("key")) && sha256.equals(stored.optString("sha256"));
            } catch (JSONException ignored) {
            }
            if (code != 201 || !echoed) {
                throw new IOException("upload -> " + code + ": " + text);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(URL url, String method) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(300_000);
        conn.setRequestProperty("Accept", "application/json");
        return conn;
    }

    private static String readBody(HttpURLConnection conn, int code) throws IOException {
        return SyncClient.readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
    }
}
