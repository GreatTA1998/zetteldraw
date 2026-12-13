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
    private final AtomicInteger claims = new AtomicInteger();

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
        java.util.Map<String, JSONObject> serverLogs = new java.util.concurrent.ConcurrentHashMap<>();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/blob")) {
                blobs.incrementAndGet();
            }
            if (path.startsWith("/sync/push")) {
                pushes.incrementAndGet();
                JSONArray logs = new JSONObject(body).optJSONArray("logs");
                if (logs != null) {
                    for (int i = 0; i < logs.length(); i++) {
                        JSONObject row = logs.getJSONObject(i);
                        serverLogs.put(row.getString("id"), row);
                    }
                }
                return applied(body);
            }
            if (path.startsWith("/sync/log-heads")) {
                JSONArray arr = new JSONArray();
                for (JSONObject row : serverLogs.values()) arr.put(row);
                return new JSONObject().put("logs", arr).toString();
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
        // Even after wiping the in-memory remote hash cache (cold restart), log-heads diff skips PUT/push.
        device.repo.clearRemoteInkHashes();
        prepare(false);
        assertEquals("unchanged logs stay off the outbox", 0, pushes.get());
        assertEquals("hashes matching cloud log-heads are not uploaded again", 0, blobs.get());
        assertEquals(2, seals.get());
        assertTrue(firstBlobs >= 0);
    }

    @Test
    public void dirtyCloudMissingBlobRecoversOnceAndSeals() throws Exception {
        // Seed one real ink log on disk + mark rev > 0 so log-heads matches and skips PUT initially.
        com.zetteldraw.penpoc.Board blank = device.repo.scratchpadPages().isEmpty()
                ? device.repo.createPage(null)
                : device.repo.scratchpadPages().get(0);
        TestInk.appendCovering(blank.paper, TestInk.stroke(10f, 20f, 8));
        device.repo.saveInk(blank);

        java.util.List<SyncStore.LiveLogEntry> manifest = device.repo.localLiveLogs();
        assertTrue("seed must produce at least one live log", !manifest.isEmpty());
        SyncStore.LiveLogEntry target = manifest.get(0);

        AtomicInteger blobPuts = new AtomicInteger();
        AtomicInteger seals = new AtomicInteger();
        java.util.Map<String, JSONObject> serverLogs = new java.util.concurrent.ConcurrentHashMap<>();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/blob/")) {
                blobPuts.incrementAndGet();
                return "{\"ok\":true}";
            }
            if (path.startsWith("/sync/push")) {
                JSONArray logs = new JSONObject(body).optJSONArray("logs");
                if (logs != null) {
                    for (int i = 0; i < logs.length(); i++) {
                        JSONObject row = logs.getJSONObject(i);
                        serverLogs.put(row.getString("id"), row);
                    }
                }
                return applied(body);
            }
            if (path.startsWith("/sync/log-heads")) {
                JSONArray arr = new JSONArray();
                for (JSONObject row : serverLogs.values()) arr.put(row);
                return new JSONObject().put("logs", arr).toString();
            }
            if (path.startsWith("/sync/prepare-transfer")) {
                int n = seals.incrementAndGet();
                if (n == 2) {
                    // Simulate dirty cloud: DB log-heads matched, R2 missing the blob on first seal.
                    return new TinyServer.Response(400, new JSONObject()
                            .put("error", "missing_blobs")
                            .put("message", "1 ink blob missing from storage")
                            .put("missing_hashes", new JSONArray().put(target.inkHash()))
                            .toString());
                }
                return "{\"ok\":true}";
            }
            return route(path);
        });
        prepare(false); // Pass 1 populates serverLogs & rev > 0.
        blobPuts.set(0);
        device.repo.clearRemoteInkHashes();
        prepare(false); // Pass 2: 0 initial PUTs, 400 missing_blobs -> 1 recovery PUT -> retry seal succeeds.
        assertEquals("only the missing hash is re-uploaded", 1, blobPuts.get());
        assertEquals("initial seal + dirty-cloud 400 + single retry seal", 3, seals.get());
    }

    @Test
    public void pullBeforeClaimResumesAfterMidPullFailureAndCommitsWithSyncedRev() throws Exception {
        AtomicInteger pullAttempts = new AtomicInteger();
        AtomicInteger commits = new AtomicInteger();
        java.util.List<Long> sentSyncedRevs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/claim-writer")) {
                long syncedRev = new JSONObject(body).optLong("synced_rev", 0L);
                sentSyncedRevs.add(syncedRev);
                if (syncedRev < 7L) {
                    return "{\"ok\":true,\"status\":\"pull_required\",\"handoff_rev\":7,\"sot_label\":\"Web\",\"sot_since\":100}";
                }
                commits.incrementAndGet();
                return "{\"ok\":true,\"status\":\"claimed\",\"sot_label\":\"Boox\",\"sot_since\":200}";
            }
            if (path.startsWith("/sync/pull")) {
                if (pullAttempts.incrementAndGet() == 1) {
                    return new TinyServer.Response(503, "{\"error\":\"transient\"}");
                }
                return "{\"cursor\":7,\"has_more\":false,\"notebooks\":[],\"boards\":[],"
                        + "\"logs\":[],\"links\":[],\"blobs\":{}}";
            }
            if (path.startsWith("/sync/push")) {
                return applied(body);
            }
            return route(path);
        });

        try {
            engine().claimFromUser();
            fail("expected mid-pull transient 503");
        } catch (IOException ignored) {
        }
        assertEquals("server must NOT have committed claim before pull reached handoff_rev", 0, commits.get());

        SyncEngine.Result ok = engine().claimFromUser();
        assertEquals("claimed", ok.claimStatus);
        assertEquals(1, commits.get());
        assertEquals(7L, device.repo.pullCursor());
        assertTrue("commit claim-writer must carry synced_rev >= 7", sentSyncedRevs.contains(7L));
    }

    @Test
    public void nonWriterPrepareStopsBeforeBlobUploadOrSeal() throws Exception {
        AtomicInteger blobs = new AtomicInteger();
        AtomicInteger pushes = new AtomicInteger();
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/claim-writer")) {
                return new TinyServer.Response(403,
                        "{\"error\":\"not_live_writer\",\"message\":\"other device live\",\"sot_label\":\"BooxA\",\"sot_since\":42}");
            }
            if (path.startsWith("/sync/blob")) blobs.incrementAndGet();
            if (path.startsWith("/sync/push")) pushes.incrementAndGet();
            if (path.startsWith("/sync/prepare-transfer")) seals.incrementAndGet();
            return route(path);
        });
        SyncEngine.Result r = engine().prepareTransfer(line -> {}, () -> false);
        assertTrue(r.blockedAsNonWriter);
        assertEquals("BooxA", r.sotLabel);
        assertEquals(42L, r.sotSince);
        assertEquals(0, blobs.get());
        assertEquals(0, pushes.get());
        assertEquals(0, seals.get());
    }

    @Test
    public void handoffTakeStillPullsBeforeItPushes() throws Exception {
        AtomicInteger seals = new AtomicInteger();
        server = new TinyServer((path, body) -> {
            if (path.startsWith("/sync/claim-writer")) {
                return claims.incrementAndGet() == 1
                        ? "{\"ok\":true,\"status\":\"claimed\"}"
                        : "{\"ok\":true,\"status\":\"already\"}";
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
        engine().claimFromUser();
        prepare(false);
        assertTrue("explicit claim pulls the cloud copy", pulls.get() > 0);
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
        Object respond(String path, String body) throws Exception;
    }

    private static final class TinyServer implements AutoCloseable {
        record Response(int code, String body) {}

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
                        Object res = handler.respond(path, raw.toString(StandardCharsets.UTF_8));
                        Response r = res instanceof Response ? (Response) res : new Response(200, String.valueOf(res));
                        byte[] bytes = r.body.getBytes(StandardCharsets.UTF_8);
                        OutputStream out = client.getOutputStream();
                        String status = r.code == 200 ? "200 OK" : r.code == 400 ? "400 Bad Request"
                                : r.code == 403 ? "403 Forbidden" : r.code + " Error";
                        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: "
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
