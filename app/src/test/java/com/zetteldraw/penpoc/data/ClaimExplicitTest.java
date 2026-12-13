package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;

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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand back stays frozen until the confirmed Claim tap.
 * Automatic entries: SyncWorker (15-minute periodic and background syncNow),
 * restore {@code run}, and Prepare. None of those may POST claim-writer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ClaimExplicitTest {
    private static final int PAGE = 400;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private TinyServer server;
    private final AtomicInteger claims = new AtomicInteger();
    private final AtomicInteger pulls = new AtomicInteger();

    @Before
    public void setUp() throws Exception {
        device = new Device("claim", tmp.newFolder("claim"), 8_000_000L);
        assertTrue(device.ensureReady());
        if (device.repo.scratchpadPages().isEmpty()) {
            device.repo.createPage(null);
        }
        Board blank = device.repo.scratchpadPages().get(0);
        for (int i = 0; i < 12; i++) {
            TestInk.appendCovering(blank.paper, TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        device.repo.saveInk(blank);
        device.repo.markSynced(device.clock.get());
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        device.close();
    }

    @Test
    public void automaticTriggersDoNotClaimWhileHandBackIsOpen() throws Exception {
        byte[] shorter = logBytes(4);
        server = handoffServer(shorter, false);
        long before = device.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        assertTrue(before > 0);

        String[] automatic = {
                "periodic-15min SyncWorker",
                "background onPause syncNow SyncWorker",
                "resume does not sync; a stray run still must not claim",
                "restore run",
                "Prepare transfer",
        };
        for (String trigger : automatic) {
            SyncEngine.Result r = trigger.startsWith("Prepare")
                    ? engine().prepareTransfer(line -> {}, () -> false)
                    : engine().run();
            assertTrue(trigger, r.blockedAsNonWriter);
            assertEquals(trigger, SyncConfig.CLAIM_READY, r.writerBlockMessage);
            assertEquals(trigger + " must not claim", 0, claims.get());
            assertEquals(trigger + " must not pull", 0, pulls.get());
            assertEquals(trigger + " must keep local ink", before,
                    device.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
        }
    }

    @Test
    public void confirmedClaimAdoptsCloudAndShelvesPendingLocalInk() throws Exception {
        byte[] shorter = logBytes(4);
        server = handoffServer(shorter, true);
        String sheetId = NotebookPaper.sheetId(null);
        assertTrue(device.db.dao().outbox(com.zetteldraw.penpoc.data.db.OutboxEntry.LOG, sheetId) != null
                || device.repo.outboxSize() >= 0);
        // Leave a pending local log so claim shelves it before the cloud body replaces the primary.
        device.repo.saveInk(device.repo.scratchpadPages().get(0));
        long before = device.repo.localInkLogBytes(sheetId);

        SyncEngine.Result refused = engine().run();
        assertTrue(refused.blockedAsNonWriter);
        assertEquals(0, claims.get());
        assertEquals(before, device.repo.localInkLogBytes(sheetId));

        SyncEngine.Result claimed = engine().claimFromUser();
        assertFalse(claimed.blockedAsNonWriter);
        assertEquals("claimed", claimed.claimStatus);
        assertTrue(claims.get() >= 1);
        assertEquals(shorter.length, device.repo.localInkLogBytes(sheetId));
        assertFalse("pending local ink is kept as a conflict copy",
                device.db.dao().conflictLogCopies().isEmpty());
    }

    private TinyServer handoffServer(byte[] shorter, boolean commitClaim) throws IOException {
        return new TinyServer((path, body) -> {
            if (path.startsWith("/healthz")) {
                return "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}";
            }
            if (path.startsWith("/web/writer")) {
                return "{\"device_id\":\"cloud\",\"device_label\":\"Cloud\",\"claimed_at\":9,"
                        + "\"handoff_open\":true,\"state\":\"handoff_open\"}";
            }
            if (path.startsWith("/sync/claim-writer")) {
                claims.incrementAndGet();
                if (!commitClaim) {
                    return "{\"ok\":true,\"status\":\"claimed\"}";
                }
                long rev = new org.json.JSONObject(body).optLong("synced_rev", 0L);
                if (rev < 7L) {
                    return "{\"ok\":true,\"status\":\"pull_required\",\"handoff_rev\":7}";
                }
                return "{\"ok\":true,\"status\":\"claimed\"}";
            }
            if (path.startsWith("/sync/pull")) {
                pulls.incrementAndGet();
                String hash = InkFileStore.sha256(shorter);
                String sheet = NotebookPaper.sheetId(null);
                NotebookLogEntity remote = new NotebookLogEntity();
                remote.id = sheet;
                return "{\"cursor\":7,\"has_more\":false,\"notebooks\":[],\"boards\":[],\"logs\":[{"
                        + "\"id\":\"" + sheet + "\",\"notebook_id\":null,\"ink_hash\":\"" + hash
                        + "\",\"ink_bytes\":" + shorter.length + ",\"slice_height\":" + PAGE
                        + ",\"created_at\":1,\"updated_at\":9,\"rev\":7}],\"links\":[],\"blobs\":{}}";
            }
            if (path.startsWith("/sync/blob/")) {
                return shorter;
            }
            if (path.startsWith("/sync/push")) {
                return "{\"results\":[]}";
            }
            return "{\"ok\":true}";
        });
    }

    private SyncEngine engine() {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(),
                "",
                "ya29.test-access",
                "t@example.com",
                "sub",
                true,
                "device-claim1");
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private static byte[] logBytes(int slices) throws Exception {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        for (int i = 0; i < slices; i++) {
            TestInk.appendCovering(paper, TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        return paper.bytes();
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
                        byte[] bytes = res instanceof byte[] ? (byte[]) res
                                : String.valueOf(res).getBytes(StandardCharsets.UTF_8);
                        OutputStream out = client.getOutputStream();
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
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
            }, "claim-explicit-tiny");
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
