package com.zetteldraw.web;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

/**
 * Boox's HttpURLConnection calls as one synchronous XHR from the engine
 * worker. The session cookie authenticates same-origin /sync/*, so the
 * placeholder bearer SyncConfig carries is not sent.
 */
final class XhrConnection extends HttpURLConnection {
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private int readTimeout;
    private byte[] response;

    XhrConnection(URL url) {
        super(url);
    }

    @Override public void connect() { }
    @Override public void disconnect() { }
    @Override public boolean usingProxy() { return false; }
    @Override public void setReadTimeout(int timeout) { readTimeout = timeout; }
    @Override public OutputStream getOutputStream() { return body; }

    @Override
    public int getResponseCode() throws IOException {
        send();
        return responseCode;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        if (getResponseCode() >= 400) throw new IOException(getRequestMethod() + " " + url.getPath() + " -> " + responseCode);
        return new ByteArrayInputStream(response);
    }

    @Override
    public InputStream getErrorStream() {
        return responseCode >= 400 && response != null ? new ByteArrayInputStream(response) : null;
    }

    @Override
    public String getHeaderField(String name) {
        return response == null ? null : header(name);
    }

    private void send() throws IOException {
        if (response != null) return;
        StringBuilder headers = new StringBuilder();
        for (Map.Entry<String, List<String>> entry : getRequestProperties().entrySet()) {
            if (entry.getKey() == null || entry.getKey().equalsIgnoreCase("Authorization")) continue;
            for (String value : entry.getValue()) headers.append(entry.getKey()).append('\n').append(value).append('\n');
        }
        byte[] payload = body.toByteArray();
        responseCode = send(getRequestMethod(), url.toString(), headers.toString(),
                getDoOutput() ? Int8Array.copyFromJavaArray(payload) : null, readTimeout);
        if (responseCode == 0) {
            throw new IOException("Can't reach zetteldraw. Your work is saved in this browser and syncs when you're back online.");
        }
        response = last().copyToJavaArray();
    }

    @JSBody(params = {"method", "url", "headers", "body", "timeout"},
            script = "return zdhttp.send(method, url, headers, body, timeout);")
    private static native int send(String method, String url, String headers, Int8Array body, int timeout);

    @JSBody(script = "return zdhttp.body();")
    private static native Int8Array last();

    @JSBody(params = "name", script = "return zdhttp.header(name);")
    private static native String header(String name);
}
