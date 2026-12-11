package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One DB {@code restoring} flag freezes the device until cloud seed finishes;
 * writer claim / push only after the flag clears.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class RestoreFreezeTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private ZettelDatabase db;
    private RoomBoardRepository repo;
    private TinyServer server;

    @Before
    public void setUp() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = tmp.newFolder("device");
        db = Room.databaseBuilder(context, ZettelDatabase.class, new File(root, "zetteldraw.db").getPath())
                .allowMainThreadQueries()
                .build();
        repo = new RoomBoardRepository(db, new InkFileStore(new File(root, "ink")), InkMirror.NONE,
                Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        db.close();
    }

    @Test
    public void restoringFlagSurvivesReopen() {
        assertFalse(repo.isRestoring());
        repo.setRestoring(true);
        assertTrue(repo.isRestoring());
        RoomBoardRepository again = new RoomBoardRepository(db, new InkFileStore(tmp.getRoot()),
                InkMirror.NONE, Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
        assertTrue("crash mid-restore must resume frozen", again.isRestoring());
        again.setRestoring(false);
        assertFalse(repo.isRestoring());
    }

    @Test
    public void restorePullClearsFlagBeforeClaimAndPush() throws Exception {
        List<String> order = new ArrayList<>();
        AtomicBoolean pushSeen = new AtomicBoolean();
        server = new TinyServer((path, out) -> {
            if (path.startsWith("/healthz")) {
                return json("{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
            }
            if (path.startsWith("/sync/log-heads")) {
                return json("{\"logs\":[]}");
            }
            if (path.startsWith("/sync/pull")) {
                order.add("pull");
                assertTrue("must stay frozen during pull", repo.isRestoring());
                return json("{\"cursor\":1,\"has_more\":false,\"notebooks\":[],\"boards\":[],"
                        + "\"logs\":[],\"links\":[],\"blobs\":{}}");
            }
            if (path.startsWith("/sync/claim-writer")) {
                order.add("claim");
                assertFalse("flag clears before writer claim", repo.isRestoring());
                return json("{\"ok\":true}");
            }
            if (path.startsWith("/sync/push")) {
                order.add("push");
                pushSeen.set(true);
                assertFalse(repo.isRestoring());
                return json("{\"results\":[]}");
            }
            if (path.startsWith("/sync/diag")) {
                return json("{\"ok\":true}");
            }
            throw new IOException("unexpected " + path);
        });

        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(),
                "",
                "ya29.test-access",
                "t@example.com",
                "sub",
                true,
                "device-test");
        assertEquals(0L, repo.lastSyncedAt());
        SyncEngine.Result r = new SyncEngine(repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, System::currentTimeMillis).run(line -> {});
        assertFalse("restore flag clears on success", repo.isRestoring());
        assertTrue(r.restoredFromCloud);
        assertTrue("pull before claim", order.indexOf("pull") >= 0);
        assertTrue("claim after pull",
                order.indexOf("claim") < 0 || order.indexOf("pull") < order.indexOf("claim"));
        assertFalse("no push of local content mid-restore",
                order.indexOf("push") >= 0 && order.indexOf("push") < order.indexOf("pull"));
    }

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private interface Handler {
        byte[] respond(String path, OutputStream out) throws Exception;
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
            }, "restore-freeze-tiny");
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
