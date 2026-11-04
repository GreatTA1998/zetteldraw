package com.zetteldraw.penpoc.sync;

import com.zetteldraw.penpoc.data.InkCompaction;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Compact &amp; back-up uploads go straight to Supabase Storage — no sync server.
 * The key is the project's public anon key, read at run time from the public
 * tip bucket ({@code tip/backup.json}: {@code {"anonKey": "…", "bucket": "backup"}})
 * so a rotation needs no new APK. The bucket's only policy lets that key
 * <em>insert</em> objects under {@code <deviceId>/<utc time>/…}: nothing in the
 * app can read, list, overwrite or delete a backup.
 */
public final class SupabaseBackup implements InkCompaction.Uploader {
    static final String PROJECT = "https://hlpefowgmozkkiydkccw.supabase.co";
    private static final String CONFIG = PROJECT + "/storage/v1/object/public/tip/backup.json";

    private final String anonKey;
    private final String bucket;

    SupabaseBackup(String anonKey, String bucket) {
        this.anonKey = anonKey;
        this.bucket = bucket;
    }

    /** Null when the project has not published a backup key yet. */
    public static SupabaseBackup load() throws IOException {
        HttpURLConnection conn = open(new URL(CONFIG), "GET", null);
        try {
            int code = conn.getResponseCode();
            if (code == 404 || code == 400) {
                return null;
            }
            String text = readBody(conn, code);
            if (code != 200) {
                throw new IOException("backup config -> " + code + ": " + text);
            }
            JSONObject json = new JSONObject(text);
            String key = json.optString("anonKey", "");
            return key.isEmpty() ? null : new SupabaseBackup(key, json.optString("bucket", "backup"));
        } catch (JSONException e) {
            throw new IOException("bad backup config", e);
        } finally {
            conn.disconnect();
        }
    }

    @Override
    public void upload(String name, byte[] bytes, String sha256) throws IOException {
        URL url = new URL(PROJECT + "/storage/v1/object/" + bucket + "/" + name);
        HttpURLConnection conn = open(url, "POST", anonKey);
        try {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type",
                    name.endsWith(".json") ? "application/json" : "application/octet-stream");
            conn.setRequestProperty("x-upsert", "false");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            String text = readBody(conn, code);
            String stored = "";
            try {
                stored = new JSONObject(text).optString("Key", "");
            } catch (JSONException ignored) {
            }
            if (code < 200 || code >= 300 || !stored.equals(bucket + "/" + name)) {
                throw new IOException("upload -> " + code + ": " + text);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(URL url, String method, String bearer) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(300_000);
        conn.setRequestProperty("Accept", "application/json");
        if (bearer != null) {
            conn.setRequestProperty("apikey", bearer);
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        return conn;
    }

    private static String readBody(HttpURLConnection conn, int code) throws IOException {
        return SyncClient.readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
    }
}
