package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Two simulated installs: only the lease holder may mutate via sync.
 * Non-writer pull must not CATCH_UP-adopt over a restored local library.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class NonWriterFreezeTest {
    private static final int PAGE = 400;
    private static final String LIVE = "device-live";
    private static final String OTHER = "device-play";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device live;
    private Device other;
    private LeaseServer server;

    @Before
    public void setUp() throws Exception {
        live = new Device("apk", tmp.newFolder("apk"), 5_000_000L);
        other = new Device("play", tmp.newFolder("play"), 5_000_000L);
        seed(live, 8);
        seed(other, 8);
        live.repo.markSynced(live.clock.get());
        other.repo.markSynced(other.clock.get());
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        live.close();
        other.close();
    }

    @Test
    public void nonWriterDoesNotAdoptLongerCloudLog() throws Exception {
        byte[] longer = logBytes(24);
        server = new LeaseServer(LIVE, "GoColor7_2", 1_704_067_200_000L, longer);
        long before = other.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        assertTrue(before > 0);

        SyncEngine.Result blocked = engine(other, OTHER).run();
        assertTrue(blocked.blockedAsNonWriter);
        assertEquals("GoColor7_2", blocked.sotLabel);
        assertEquals(1_704_067_200_000L, blocked.sotSince);
        assertEquals("frozen copy must keep local ink", before,
                other.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
        assertEquals(0, server.pullsOn(OTHER));
    }

    @Test
    public void liveWriterKeepsLocalAgainstLongerRemote() throws Exception {
        byte[] longer = logBytes(24);
        server = new LeaseServer(LIVE, "GoColor7_2", 1_704_067_200_000L, longer);
        long before = live.repo.localInkLogBytes(NotebookPaper.sheetId(null));

        SyncEngine.Result r = engine(live, LIVE).run();
        assertFalse(r.blockedAsNonWriter);
        assertEquals(before, live.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
        assertEquals("live Google writer is strictly push-only (I-8)", 0, server.pullsOn(LIVE));
    }

    @Test
    public void alreadyRestoredNonWriterDoesNotReenterCatchUp() throws Exception {
        byte[] longer = logBytes(24);
        other.close();
        other = new Device("play", tmp.newFolder("play-seeded"), 5_000_000L);
        seed(other, 8);
        SyncStore.PullPage seeded = new SyncStore.PullPage();
        seeded.cursor = 7;
        other.repo.applyPull(seeded);
        assertEquals(0L, other.repo.lastSyncedAt());
        assertTrue(other.repo.pullCursor() > 0);
        long before = other.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        server = new LeaseServer(LIVE, "GoColor7_2", 1_704_067_200_000L, longer);
        SyncEngine.Result r = engine(other, OTHER).run();
        assertTrue(r.blockedAsNonWriter);
        assertFalse("must not treat a seeded copy as a fresh restore", r.restoredFromCloud);
        assertEquals(before, other.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
        assertEquals(0, server.pullsOn(OTHER));
    }

    @Test
    public void catchUpPolicyWouldAdoptButEngineLeavesFrozenCopyAlone() throws Exception {
        byte[] longer = logBytes(20);
        other.repo.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
        long before = other.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        pullLog(other, longer, 99);
        assertEquals("policy CATCH_UP still adopts if applied directly",
                longer.length, other.repo.localInkLogBytes(NotebookPaper.sheetId(null)));

        // Re-seed shorter local, then prove SyncEngine non-writer path does not apply that adopt.
        other.close();
        other = new Device("play", tmp.newFolder("play2"), 5_000_000L);
        seed(other, 8);
        other.repo.markSynced(other.clock.get());
        before = other.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        server = new LeaseServer(LIVE, "GoColor7_2", 1_704_067_200_000L, longer);
        engine(other, OTHER).run();
        assertEquals(before, other.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
    }

    private SyncEngine engine(Device device, String deviceId) {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(),
                "",
                "ya29.test-access",
                "t@example.com",
                "sub",
                true,
                deviceId);
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private static void seed(Device device, int slices) throws Exception {
        assertTrue(device.ensureReady());
        if (device.repo.scratchpadPages().isEmpty()) {
            device.repo.createPage(null);
        }
        Board blank = device.repo.scratchpadPages().get(0);
        for (int i = 0; i < slices; i++) {
            TestInk.appendCovering(blank.paper(), TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        device.repo.saveInk(blank);
    }

    private static byte[] logBytes(int slices) throws Exception {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        for (int i = 0; i < slices; i++) {
            TestInk.appendCovering(paper, TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        return paper.bytes();
    }

    private static void pullLog(Device device, byte[] bytes, long rev) throws Exception {
        String sheetId = NotebookPaper.sheetId(null);
        NotebookLogEntity local = device.db.dao().notebookLog(sheetId);
        NotebookLogEntity remote = local == null ? new NotebookLogEntity() : local.copy();
        remote.id = sheetId;
        remote.notebookId = null;
        remote.inkHash = InkFileStore.sha256(bytes);
        remote.inkBytes = bytes.length;
        remote.sliceHeight = PAGE;
        remote.rev = rev;
        remote.updatedAt = device.clock.get() + 60_000;
        remote.deletedAt = null;
        remote.conflictOf = null;
        if (remote.createdAt == 0L) {
            remote.createdAt = device.clock.get();
        }
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.logs.add(remote);
        page.blobs.put(remote.inkHash, bytes);
        page.cursor = rev;
        device.repo.applyPull(page);
    }

    private static final class LeaseServer implements AutoCloseable {
        private final ServerSocket socket;
        private final Thread thread;
        private final String liveId;
        private final String label;
        private final long claimedAt;
        private final byte[] longer;
        private final AtomicInteger livePulls = new AtomicInteger();
        private final AtomicInteger otherPulls = new AtomicInteger();
        private volatile String lastDevice = LIVE;

        LeaseServer(String liveId, String label, long claimedAt, byte[] longer) throws IOException {
            this.liveId = liveId;
            this.label = label;
            this.claimedAt = claimedAt;
            this.longer = longer;
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(this::loop, "lease-tiny");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        int pullsOn(String deviceId) {
            return LIVE.equals(deviceId) ? livePulls.get() : otherPulls.get();
        }

        private void loop() {
            while (!socket.isClosed()) {
                try (Socket client = socket.accept()) {
                    handle(client);
                } catch (Exception e) {
                    if (!socket.isClosed()) {
                        e.printStackTrace();
                    }
                }
            }
        }

        private void handle(Socket client) throws Exception {
            BufferedInputStream in = new BufferedInputStream(client.getInputStream());
            String requestLine = readLine(in);
            int length = 0;
            String line;
            StringBuilder body = new StringBuilder();
            while (!(line = readLine(in)).isEmpty()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(15).trim());
                }
            }
            for (int i = 0; i < length; i++) {
                int c = in.read();
                if (c >= 0) {
                    body.append((char) c);
                }
            }
            String path = requestLine.split(" ")[1];
            String payload = body.toString();
            if (payload.contains(LIVE)) {
                lastDevice = LIVE;
            } else if (payload.contains(OTHER)) {
                lastDevice = OTHER;
            }
            OutputStream out = client.getOutputStream();
            if (path.startsWith("/healthz")) {
                write(out, 200, "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
                return;
            }
            if (path.startsWith("/sync/claim-writer")) {
                if (!liveId.equals(lastDevice) && !payload.contains(liveId)) {
                    write(out, 403, "{\"error\":\"not_live_writer\",\"message\":\"not live\"}");
                    return;
                }
                write(out, 200, "{\"ok\":true,\"status\":\"already\"}");
                return;
            }
            if (path.startsWith("/web/writer")) {
                write(out, 200, "{\"device_id\":\"" + liveId + "\",\"device_label\":\"" + label
                        + "\",\"claimed_at\":" + claimedAt + "}");
                return;
            }
            if (path.startsWith("/sync/pull")) {
                if (LIVE.equals(lastDevice)) {
                    livePulls.incrementAndGet();
                } else {
                    otherPulls.incrementAndGet();
                }
                String hash = InkFileStore.sha256(longer);
                String sheet = NotebookPaper.sheetId(null);
                write(out, 200, "{\"cursor\":2,\"has_more\":false,\"notebooks\":[],\"boards\":[],"
                        + "\"logs\":[{\"id\":\"" + sheet + "\",\"notebook_id\":null,\"ink_hash\":\""
                        + hash + "\",\"ink_bytes\":" + longer.length + ",\"slice_height\":" + PAGE
                        + ",\"rev\":2,\"updated_at\":9,\"created_at\":1}],"
                        + "\"links\":[],\"blobs\":{}}");
                return;
            }
            if (path.startsWith("/sync/blob/")) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                        + longer.length + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(longer);
                out.flush();
                return;
            }
            if (path.startsWith("/sync/push")) {
                write(out, 200, "{\"results\":[]}");
                return;
            }
            if (path.startsWith("/sync/log-heads") || path.startsWith("/sync/diag")) {
                write(out, 200, path.startsWith("/sync/diag") ? "{\"ok\":true}" : "{\"logs\":[]}");
                return;
            }
            write(out, 404, "{\"error\":\"not_found\"}");
        }

        private static void write(OutputStream out, int code, String json) throws IOException {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            String status = code == 200 ? "200 OK" : code == 403 ? "403 Forbidden" : "404 Not Found";
            out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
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
