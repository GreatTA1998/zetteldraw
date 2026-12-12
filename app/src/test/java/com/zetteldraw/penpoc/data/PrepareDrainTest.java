package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Prepare drains a leftover outbox itself and seals only after the outbox is empty. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PrepareDrainTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private TinyServer server;

    @Before
    public void setUp() throws Exception {
        device = new Device("prep", tmp.newFolder("prep"), 30_000L);
        assertTrue(device.ensureReady());
        device.repo.markSynced(device.clock.get());
        assertTrue("seed leaves queued changes", device.repo.outboxSize() > 0);
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        device.close();
    }

    private final AtomicInteger pulls = new AtomicInteger();

    @Test
    public void onePrepareDrainsAPushThatAppliedNothingTheFirstTime() throws Exception {
        AtomicInteger pushes = new AtomicInteger();
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/pull")) {
                pulls.incrementAndGet();
            }
            if (path.startsWith("/sync/push")) {
                if (pushes.incrementAndGet() == 1) {
                    return "{\"results\":[]}";
                }
                return applied(body);
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                seals.incrementAndGet();
                assertEquals("seal only after the outbox drained", 0, device.repo.outboxSize());
                return "{\"ok\":true}";
            }
            return route(path);
        });
        prepare(false);
        assertEquals(0, device.repo.outboxSize());
        assertTrue("first push left the queue", pushes.get() >= 2);
        assertEquals(1, seals.get());
        assertEquals("lease holder Prepare does not pull", 0, pulls.get());
    }

    @Test
    public void unchangedLibraryPrepareDoesNotPushOrUploadAgain() throws Exception {
        AtomicInteger pushes = new AtomicInteger();
        AtomicInteger blobs = new AtomicInteger();
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/blob")) {
                blobs.incrementAndGet();
            }
            if (path.startsWith("/sync/push")) {
                pushes.incrementAndGet();
                return applied(body);
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                seals.incrementAndGet();
                return "{\"ok\":true}";
            }
            return route(path);
        });
        prepare(false);
        int firstPushes = pushes.get();
        int firstBlobs = blobs.get();
        assertTrue(firstPushes > 0);
        pushes.set(0);
        blobs.set(0);
        prepare(false);
        assertEquals("unchanged logs stay off the outbox", 0, pushes.get());
        assertEquals("hashes already on the host are not uploaded again", 0, blobs.get());
        assertEquals(2, seals.get());
        assertTrue(firstBlobs >= 0);
    }

    @Test
    public void handoffTakeStillPullsBeforeItPushes() throws Exception {
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/claim-writer")) {
                return "{\"ok\":true,\"status\":\"claimed\"}";
            }
            if (path.startsWith("/sync/pull")) {
                pulls.incrementAndGet();
                return route(path);
            }
            if (path.startsWith("/sync/push")) {
                return applied(body);
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                seals.incrementAndGet();
                return "{\"ok\":true}";
            }
            return route(path);
        });
        prepare(false);
        assertTrue("handoff take pulls the cloud copy", pulls.get() > 0);
        assertEquals(1, seals.get());
    }

    @Test
    public void stuckOutboxFailsWithTheRemainingCountAndDoesNotSeal() throws Exception {
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/push")) {
                return "{\"results\":[]}";
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                seals.incrementAndGet();
                return "{\"ok\":true}";
            }
            return route(path);
        });
        try {
            prepare(false);
            fail("expected drain failure");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("did not finish"));
            assertTrue(e.getMessage(), e.getMessage().contains("log ") || e.getMessage().contains("notebook "));
            assertTrue(e.getMessage(), e.getMessage().contains("cloud push did not clear it"));
            assertTrue(e.getMessage(), !e.getMessage().contains("caught up"));
        }
        assertEquals(0, seals.get());
        assertTrue(device.repo.outboxSize() > 0);
    }

    @Test
    public void cancelBeforeSealDoesNotCallPrepareTransfer() throws Exception {
        AtomicInteger seals = new AtomicInteger();
        AtomicBoolean cancel = new AtomicBoolean(false);
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/push")) {
                cancel.set(true);
                return applied(body);
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                seals.incrementAndGet();
                return "{\"ok\":true}";
            }
            return route(path);
        });
        try {
            engine().prepareTransfer(line -> {}, cancel::get);
            fail("expected cancel");
        } catch (IOException e) {
            assertEquals("Prepare cancelled", e.getMessage());
        }
        assertEquals(0, seals.get());
    }

    private void prepare(boolean cancel) throws IOException {
        engine().prepareTransfer(line -> {}, () -> cancel);
    }

    private SyncEngine engine() {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(),
                "",
                "ya29.test-access",
                "t@example.com",
                "sub",
                true,
                "device-prep1");
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private static String route(String path) {
        if (path.startsWith("/healthz")) {
            return "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}";
        }
        if (path.startsWith("/sync/claim-writer")) {
            return "{\"ok\":true,\"status\":\"already\"}";
        }
        if (path.startsWith("/web/writer")) {
            return "{\"device_id\":\"device-prep1\",\"device_label\":\"Boox\",\"claimed_at\":1}";
        }
        if (path.startsWith("/sync/pull")) {
            return "{\"cursor\":1,\"has_more\":false,\"notebooks\":[],\"boards\":[],"
                    + "\"logs\":[],\"links\":[],\"blobs\":{}}";
        }
        if (path.startsWith("/sync/blob") || path.startsWith("/sync/diag")
                || path.startsWith("/sync/log-heads")) {
            return "{\"ok\":true,\"logs\":[]}";
        }
        return "{\"ok\":true}";
    }

    private static String applied(String body) throws Exception {
        JSONObject json = new JSONObject(body);
        JSONArray results = new JSONArray();
        addApplied(results, json.optJSONArray("notebooks"), "notebook");
        addApplied(results, json.optJSONArray("logs"), "log");
        addApplied(results, json.optJSONArray("links"), "link");
        return new JSONObject().put("results", results).toString();
    }

    private static void addApplied(JSONArray results, JSONArray rows, String entity) throws Exception {
        if (rows == null) {
            return;
        }
        for (int i = 0; i < rows.length(); i++) {
            results.put(new JSONObject()
                    .put("entity", entity)
                    .put("id", rows.getJSONObject(i).getString("id"))
                    .put("status", "applied")
                    .put("rev", 1));
        }
    }

    private interface Handler {
        String respond(String path, String body) throws Exception;
    }

    private static final class TinyServer implements AutoCloseable {
        private final ServerSocket socket;
        private final Thread thread;

        TinyServer(Handler handler) throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        BufferedInputStream in = new BufferedInputStream(client.getInputStream());
                        String requestLine = readLine(in);
                        int length = 0;
                        String line;
                        while (!(line = readLine(in)).isEmpty()) {
                            if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                                length = Integer.parseInt(line.substring(15).trim());
                            }
                        }
                        ByteArrayOutputStream raw = new ByteArrayOutputStream();
                        for (int i = 0; i < length; i++) {
                            raw.write(in.read());
                        }
                        String path = requestLine.split(" ")[1];
                        String response = handler.respond(path, raw.toString(StandardCharsets.UTF_8));
                        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = client.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                + bytes.length + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.write(bytes);
                        out.flush();
                    } catch (Exception e) {
                        if (!socket.isClosed()) {
                            e.printStackTrace();
                        }
                    }
                }
            }, "prepare-drain-tiny");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        private static String readLine(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1 && c != '\n') {
                if (c != '\r') {
                    line.append((char) c);
                }
            }
            return line.toString();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
