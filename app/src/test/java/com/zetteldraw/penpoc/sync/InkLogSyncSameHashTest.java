package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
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

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stale Postgres {@code ink_bytes} (larger than the content-addressed R2 object)
 * must not re-GET the same hash forever during catch-up length sync.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class InkLogSyncSameHashTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private ZettelDatabase db;
    private RoomBoardRepository repo;
    private TinyServer server;
    private final AtomicInteger blobGets = new AtomicInteger();

    @Before
    public void setUp() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = tmp.newFolder("device");
        db = Room.databaseBuilder(context, ZettelDatabase.class, new File(root, "zetteldraw.db").getPath())
                .allowMainThreadQueries()
                .build();
        repo = new RoomBoardRepository(db, new InkFileStore(new File(root, "ink")), InkMirror.NONE,
                Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
        assertTrue(repo.ensureSheet(null, 800));
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        db.close();
    }

    @Test
    public void lengthSyncSkipsWhenHashMatchesEvenIfRemoteBytesLookLonger() throws Exception {
        byte[] body = "short-ink".getBytes(StandardCharsets.UTF_8);
        String hash = InkFileStore.sha256(body);
        String logId = NotebookPaper.SCRATCHPAD_ID;

        NotebookLogEntity local = new NotebookLogEntity();
        local.id = logId;
        local.notebookId = null;
        local.inkHash = hash;
        local.inkBytes = body.length;
        local.rev = 1;
        local.updatedAt = 1;
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.logs.add(local);
        page.blobs.put(hash, body);
        page.cursor = 1;
        repo.applyPull(page);
        assertEquals(hash, repo.localInkLogHash(logId));
        assertEquals(body.length, repo.localInkLogBytes(logId));

        server = new TinyServer(path -> {
            if (path.startsWith("/sync/log-heads")) {
                JSONObject row = new JSONObject()
                        .put("id", logId)
                        .put("notebook_id", JSONObject.NULL)
                        .put("ink_hash", hash)
                        .put("ink_bytes", 6_788_512)
                        .put("rev", 2)
                        .put("updated_at", 2);
                return new JSONObject().put("logs", new JSONArray().put(row)).toString();
            }
            if (path.startsWith("/sync/blob/")) {
                blobGets.incrementAndGet();
                return body;
            }
            if (path.startsWith("/healthz")) {
                return "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}";
            }
            throw new IOException("unexpected " + path);
        });

        SyncConfig config = new SyncConfig("http://127.0.0.1:" + server.port(), "t", "device-test");
        repo.setInkPullPolicy(SyncStore.InkPullPolicy.CATCH_UP);
        int adopted = new InkLogSync(repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION))
                .syncLengths();
        assertEquals(0, adopted);
        assertEquals("must not re-download content-addressed ink", 0, blobGets.get());
    }

    private static final class TinyServer implements AutoCloseable {
        interface Handler {
            Object handle(String path) throws Exception;
        }

        private final ServerSocket socket;
        private final Thread thread;
        private volatile boolean closed;

        TinyServer(Handler handler) throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!closed) {
                    try (Socket client = socket.accept()) {
                        byte[] req = client.getInputStream().readNBytes(4096);
                        String head = new String(req, StandardCharsets.UTF_8);
                        String path = head.split("\\s+")[1];
                        Object body = handler.handle(path);
                        byte[] bytes = body instanceof byte[] b ? b
                                : body.toString().getBytes(StandardCharsets.UTF_8);
                        String type = body instanceof byte[]
                                ? "application/octet-stream" : "application/json";
                        try (OutputStream out = client.getOutputStream()) {
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                                    + "\r\nContent-Length: " + bytes.length
                                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                            out.write(bytes);
                        }
                    } catch (Exception ignored) {
                        if (closed) {
                            return;
                        }
                    }
                }
            }, "ink-log-sync-test");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void close() {
            closed = true;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
