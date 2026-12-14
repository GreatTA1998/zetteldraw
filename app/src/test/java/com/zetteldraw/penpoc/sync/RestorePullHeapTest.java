package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.TestInk;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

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
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Cold restore of a large synthetic library must finish under a 256MB heap
 * (Boox-class). Run with {@code ZD_TEST_HEAP=256m}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class RestorePullHeapTest {
    private static final int NOTEBOOKS = 120;
    private static final int SLICES_PER = 8;
    private static final int PAGE = 800;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private ZettelDatabase db;
    private RoomBoardRepository repo;
    private TinyServer server;
    private final Map<String, byte[]> blobs = new HashMap<>();
    /** notebookId → ink_hash */
    private final Map<String, String> hashByNotebook = new HashMap<>();
    private String[] notebookIds;
    private volatile int blobGets;
    private volatile int blobBodies;
    /** From this GET on, three in a row fail: every attempt SyncClient makes for one blob. */
    private volatile int failBlobsFrom;

    @Before
    public void setUp() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = tmp.newFolder("device");
        db = Room.databaseBuilder(context, ZettelDatabase.class, new File(root, "zetteldraw.db").getPath())
                .allowMainThreadQueries()
                .build();
        repo = new RoomBoardRepository(db, new InkFileStore(new File(root, "ink")), InkMirror.NONE,
                Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
        notebookIds = new String[NOTEBOOKS];
        for (int i = 0; i < NOTEBOOKS; i++) {
            String nb = UUID.randomUUID().toString();
            notebookIds[i] = nb;
            byte[] body = fatLog(SLICES_PER);
            String hash = InkFileStore.sha256(body);
            blobs.put(hash, body);
            hashByNotebook.put(nb, hash);
        }
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        db.close();
    }

    @Test
    public void coldRestoreCompletesUnderDeviceHeap() throws Exception {
        server = new TinyServer(this::respond);

        SyncConfig config = new SyncConfig("http://127.0.0.1:" + server.port(), "t", "d");
        Runtime rt = Runtime.getRuntime();
        System.gc();
        long before = rt.totalMemory() - rt.freeMemory();
        SyncEngine.Result r = new SyncEngine(repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, System::currentTimeMillis).run(line -> {
                });
        assertTrue("restore should seed from cloud", r.restoredFromCloud || r.pulledNotebooks > 0);
        assertTrue("expected many notebooks pulled, got " + r.pulledNotebooks, r.pulledNotebooks >= NOTEBOOKS);
        System.gc();
        long after = rt.totalMemory() - rt.freeMemory();
        long delta = Math.max(0L, after - before);
        // Bound growth from this pass (suite-absolute heap is noisy under Robolectric).
        assertTrue("restore heap growth should stay well under 256MB, delta=" + delta + " after=" + after,
                delta < 220L * 1024 * 1024);
    }

    /** The web's restore: one page per pass, {@code more} until the last, then idle passes download nothing. */
    @Test
    public void restoreOnePagePerRunResumesAndAnIdleSyncFetchesNoBlob() throws Exception {
        SyncEngine engine = browserEngine();
        int runs = 0;
        while (engine.run().more) {
            runs++;
        }
        assertEquals((NOTEBOOKS + SyncEngine.PULL_LIMIT - 1) / SyncEngine.PULL_LIMIT, runs + 1);
        assertEquals("every log downloaded once", NOTEBOOKS, blobGets);
        for (String nb : notebookIds) {
            assertEquals(hashByNotebook.get(nb), repo.localInkLogHash(nb));
        }
        blobGets = 0;
        assertFalse(engine.run().more);
        engine.run();
        assertEquals("idle syncs download nothing", 0, blobGets);
    }

    /** A pass that dies mid-page pulls that page again, but no log already on disk is downloaded again. */
    @Test
    public void aFailedPassNeverDownloadsALogThatLanded() throws Exception {
        SyncEngine engine = browserEngine();
        failBlobsFrom = SyncEngine.PULL_LIMIT + 5;
        try {
            while (engine.run().more) {
                // restoring
            }
            fail("the blob outage should stop the pass");
        } catch (IOException expected) {
            // pages before the outage landed; the failing page stays behind the cursor
        }
        while (engine.run().more) {
            // resumes at the cursor
        }
        assertFalse(repo.isRestoring());
        assertEquals("each log's body served once", NOTEBOOKS, blobBodies);
    }

    private SyncEngine browserEngine() throws IOException {
        server = new TinyServer(this::respond);
        SyncConfig config = new SyncConfig("http://127.0.0.1:" + server.port(), "", "browser-session", "", "", true, "web-test");
        SyncEngine engine = new SyncEngine(repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, System::currentTimeMillis);
        engine.setPullPagesPerRun(1);
        return engine;
    }

    private byte[] respond(String path, OutputStream out) throws Exception {
        if (path.startsWith("/healthz")) {
            return json("{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
        }
        if (path.startsWith("/sync/claim-writer")) {
            return json("{\"ok\":true}");
        }
        if (path.startsWith("/sync/log-heads")) {
            JSONArray logs = new JSONArray();
            for (String nb : notebookIds) {
                String hash = hashByNotebook.get(nb);
                logs.put(new JSONObject()
                        .put("id", nb)
                        .put("ink_hash", hash)
                        .put("ink_bytes", blobs.get(hash).length));
            }
            return json(new JSONObject().put("logs", logs).toString());
        }
        if (path.startsWith("/sync/blob/")) {
            blobGets++;
            String hash = path.substring("/sync/blob/".length()).split("\\?")[0];
            byte[] body = blobs.get(hash);
            if (failBlobsFrom > 0 && blobGets >= failBlobsFrom && blobGets < failBlobsFrom + 3) {
                body = null;
            }
            if (body != null) {
                blobBodies++;
            }
            if (body == null) {
                out.write(("HTTP/1.1 404 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                return null;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(body);
            return null;
        }
        if (path.startsWith("/sync/pull")) {
            long since = Long.parseLong(path.replaceAll(".*since=(\\d+).*", "$1"));
            int limit = 12;
            if (path.contains("limit=")) {
                limit = Integer.parseInt(path.replaceAll(".*limit=(\\d+).*", "$1"));
            }
            return json(pullPage(since, limit).toString());
        }
        if (path.startsWith("/sync/push")) {
            return json("{\"results\":[]}");
        }
        if (path.startsWith("/sync/diag")) {
            return json("{\"ok\":true}");
        }
        return json("{\"error\":\"not_found\"}");
    }

    private JSONObject pullPage(long since, int limit) throws Exception {
        JSONArray notebooks = new JSONArray();
        JSONArray logs = new JSONArray();
        int start = (int) Math.min(Math.max(since, 0), notebookIds.length);
        int end = Math.min(notebookIds.length, start + limit);
        for (int i = start; i < end; i++) {
            String nb = notebookIds[i];
            String hash = hashByNotebook.get(nb);
            notebooks.put(new JSONObject()
                    .put("id", nb)
                    .put("title", "n" + i)
                    .put("position", String.format(Locale.US, "%016x", i))
                    .put("parent_id", JSONObject.NULL)
                    .put("created_at", 1)
                    .put("updated_at", 1)
                    .put("rev", 1)
                    .put("deleted_at", JSONObject.NULL)
                    .put("archived", false));
            logs.put(new JSONObject()
                    .put("id", nb)
                    .put("notebook_id", nb)
                    .put("ink_hash", hash)
                    .put("ink_bytes", blobs.get(hash).length)
                    .put("slice_height", PAGE)
                    .put("created_at", 1)
                    .put("rev", 1)
                    .put("updated_at", 1)
                    .put("deleted_at", JSONObject.NULL)
                    .put("conflict_of", JSONObject.NULL));
        }
        return new JSONObject()
                .put("cursor", end)
                .put("has_more", end < notebookIds.length)
                .put("notebooks", notebooks)
                .put("boards", new JSONArray())
                .put("logs", logs)
                .put("links", new JSONArray())
                .put("blobs", new JSONObject());
    }

    private static byte[] fatLog(int slices) throws Exception {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        for (int i = 0; i < slices; i++) {
            for (int s = 0; s < 12; s++) {
                TestInk.appendCovering(paper, TestInk.stroke(10f + s, i * PAGE + 20f + s * 3f, 16));
            }
        }
        return paper.bytes();
    }

    private interface Handler {
        /** Return JSON bytes helper, or null if handler already wrote the response. */
        byte[] respond(String path, OutputStream out) throws Exception;
    }

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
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
                        for (int i = 0; i < length; i++) {
                            in.read();
                        }
                        String path = requestLine.split(" ")[1];
                        OutputStream out = client.getOutputStream();
                        byte[] body = handler.respond(path, out);
                        if (body != null) {
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.UTF_8));
                            out.write(body);
                        }
                        out.flush();
                    } catch (Exception e) {
                        if (!socket.isClosed()) {
                            e.printStackTrace();
                        }
                    }
                }
            }, "restore-heap-tiny");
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
