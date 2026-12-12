package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.sync.PageOrderConverge;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM harness for Hand-back page order. Run with
 * {@code ./gradlew :app:testDebugUnitTest --tests com.zetteldraw.penpoc.data.PageOrderConvergeTest}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PageOrderConvergeTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private TinyServer server;

    @Before
    public void setUp() throws Exception {
        device = new Device("converge", tmp.newFolder("converge"), 40_000L);
        device.repo.markSynced(device.clock.get());
    }

    @After
    public void tearDown() {
        PageOrderConverge.afterOp = null;
        if (server != null) {
            server.close();
        }
        device.close();
    }

    @Test
    public void manyDeletesKeepSurvivingStrokes() throws Exception {
        ArrayList<String> ids = scratchPages(16);
        Map<String, Integer> strokes = strokeCounts(null);
        ArrayList<String> deleted = new ArrayList<>();
        ArrayList<String> kept = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            if (i % 3 != 0) {
                deleted.add(ids.get(i));
            } else {
                kept.add(ids.get(i));
            }
        }
        JSONObject answer = answer(List.of(target(null, kept)), deleted);
        int ops = applyCounting(answer);
        assertEquals(1 + deleted.size(), ops);
        assertEquals(kept, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
        assertStrokes(strokes, deleted);
    }

    @Test
    public void reverseUsesLongestSubsequenceMoves() throws Exception {
        ArrayList<String> ids = scratchPages(12);
        Map<String, Integer> strokes = strokeCounts(null);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        int kept = PageOrderConverge.longestKept(desired, ids).size();
        assertEquals(1, kept);
        JSONObject answer = answer(List.of(target(null, desired)), List.of());
        int ops = applyCounting(answer);
        assertEquals(1 + desired.size() - kept, ops);
        assertEquals(desired, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
        assertStrokes(strokes, List.of());
    }

    @Test
    public void pagesMoveAcrossScratchpadAndTwoNotebooks() throws Exception {
        ArrayList<String> scratch = scratchPages(4);
        String a = device.repo.createNotebook("alpha").id();
        String b = device.repo.createNotebook("beta").id();
        device.ensureReady(a);
        device.ensureReady(b);
        ArrayList<String> alpha = notebookPages(a, 3);
        ArrayList<String> beta = notebookPages(b, 3);
        Map<String, Integer> strokes = new HashMap<>();
        strokes.putAll(strokeCounts(null));
        strokes.putAll(strokeCounts(a));
        strokes.putAll(strokeCounts(b));

        String deleted = scratch.get(1);
        ArrayList<String> wantScratch = new ArrayList<>(List.of(scratch.get(3), alpha.get(0), scratch.get(0)));
        ArrayList<String> wantAlpha = new ArrayList<>(List.of(beta.get(2), alpha.get(2), alpha.get(1)));
        ArrayList<String> wantBeta = new ArrayList<>(List.of(scratch.get(2), beta.get(0), beta.get(1)));
        JSONObject answer = answer(
                List.of(target(null, wantScratch), target(a, wantAlpha), target(b, wantBeta)),
                List.of(deleted));
        applyCounting(answer);
        assertEquals(wantScratch, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
        assertEquals(wantAlpha, device.repo.diskPageIds(a));
        assertEquals(wantBeta, device.repo.diskPageIds(b));
        assertStrokes(strokes, List.of(deleted));
        assertFalse(onAnyDisk(deleted));
    }

    @Test
    public void crashAfterEveryOpResumesFromTheBases() throws Exception {
        ArrayList<String> scratch = scratchPages(6);
        String a = device.repo.createNotebook("alpha").id();
        device.ensureReady(a);
        ArrayList<String> alpha = notebookPages(a, 4);
        Map<String, Integer> strokes = new HashMap<>();
        strokes.putAll(strokeCounts(null));
        strokes.putAll(strokeCounts(a));
        String deleted = scratch.get(2);
        ArrayList<String> wantScratch = new ArrayList<>(List.of(alpha.get(3), scratch.get(5), scratch.get(0)));
        ArrayList<String> wantAlpha = new ArrayList<>(List.of(scratch.get(4), scratch.get(1), alpha.get(1), alpha.get(2), alpha.get(0), scratch.get(3)));
        // Bases must differ from the desired lists so step 1 reinstalls after a crash.
        forceBaseMismatch(null);
        forceBaseMismatch(a);
        JSONObject answer = answer(List.of(target(null, wantScratch), target(a, wantAlpha)), List.of(deleted));
        // Restore the captured bases into the answer hashes, then make local hashes differ again.
        // forceBaseMismatch already changed disk; answer() hashed the changed disk. Rebuild from saved bases.
        answer = answerFromBases(wantScratch, wantAlpha, deleted, a);

        int ops = countOps(answer);
        assertTrue(ops > 2);
        for (int stop = 1; stop <= ops; stop++) {
            reinstallSavedBases(a);
            int[] seen = {0};
            int limit = stop;
            PageOrderConverge.afterOp = () -> {
                if (++seen[0] == limit) {
                    throw new RuntimeException("crash");
                }
            };
            try {
                PageOrderConverge.apply(device.repo, answer, this::blob);
                fail("crash " + stop + " did not fire");
            } catch (RuntimeException e) {
                assertEquals("crash", e.getMessage());
            }
            PageOrderConverge.afterOp = null;
            PageOrderConverge.apply(device.repo, answer, this::blob);
            assertEquals(wantScratch, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
            assertEquals(wantAlpha, device.repo.diskPageIds(a));
            assertFalse(onAnyDisk(deleted));
            assertStrokes(strokes, List.of(deleted));
        }
    }

    @Test
    public void claimPullsThenConvergesThenSendsTheRevision() throws Exception {
        ArrayList<String> ids = scratchPages(5);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        String deleted = ids.get(0);
        desired.remove(deleted);
        JSONObject converge = answer(List.of(target(null, desired)), List.of(deleted));
        long rev = 44L;
        converge.put("status", "converge_required");
        converge.put("page_order_rev", rev);
        AtomicInteger claims = new AtomicInteger();
        Map<String, byte[]> blobs = snapshotBlobs();
        server = new TinyServer((path, body, raw) -> {
            if (path.startsWith("/healthz")) {
                return json(200, "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
            }
            if (path.startsWith("/sync/claim-writer")) {
                JSONObject req = new JSONObject(body);
                assertEquals(1, req.getInt("page_order"));
                int n = claims.incrementAndGet();
                if (n == 1) {
                    assertFalse(req.has("page_order_rev"));
                    return json(200, "{\"ok\":true,\"status\":\"pull_required\",\"handoff_rev\":1}");
                }
                if (n == 2) {
                    assertFalse(req.has("page_order_rev"));
                    return json(200, converge.toString());
                }
                assertEquals(rev, req.getLong("page_order_rev"));
                assertEquals(desired, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
                return json(200, "{\"ok\":true,\"status\":\"claimed\"}");
            }
            if (path.startsWith("/sync/blob/")) {
                String hash = path.substring("/sync/blob/".length());
                byte[] bytes = blobs.get(hash);
                if (bytes == null) {
                    return new TinyServer.Response(404, "missing".getBytes(StandardCharsets.UTF_8), "text/plain");
                }
                return new TinyServer.Response(200, bytes, "application/octet-stream");
            }
            if (path.startsWith("/sync/pull")) {
                return json(200, "{\"cursor\":1,\"has_more\":false,\"notebooks\":[],\"boards\":[],\"logs\":[],\"links\":[],\"blobs\":{}}");
            }
            if (path.startsWith("/sync/push")) {
                return json(200, applied(body));
            }
            if (path.startsWith("/web/writer")) {
                return json(200, "{\"device_id\":\"device-converge\",\"device_label\":\"Boox\",\"claimed_at\":1}");
            }
            return json(200, "{\"ok\":true,\"logs\":[]}");
        });
        SyncEngine.Result result = engine().run();
        assertEquals("claimed", result.claimStatus);
        assertFalse(result.blockedAsNonWriter);
        assertEquals(3, claims.get());
        assertEquals(desired, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
    }

    @Test
    public void oldServerIgnoresPageOrderAndClaims() throws Exception {
        scratchPages(2);
        List<String> before = device.repo.diskPageIds(NotebookPaper.sheetId(null));
        server = claimServer(body -> json(200, "{\"ok\":true,\"status\":\"already\"}"));
        SyncEngine.Result result = engine().run();
        assertEquals("already", result.claimStatus);
        assertEquals(before, device.repo.diskPageIds(NotebookPaper.sheetId(null)));
    }

    @Test
    public void oldVersionRefusalKeepsTheUpdateMessage() throws Exception {
        scratchPages(1);
        server = claimServer(body -> new TinyServer.Response(403,
                "{\"error\":\"not_live_writer\",\"message\":\"Update Zetteldraw to finish this Hand back.\"}"
                        .getBytes(StandardCharsets.UTF_8),
                "application/json"));
        SyncEngine.Result result = engine().run();
        assertTrue(result.blockedAsNonWriter);
        assertEquals("Update Zetteldraw to finish this Hand back.", result.writerBlockMessage);
    }

    private final Map<String, byte[]> savedBases = new HashMap<>();

    private JSONObject answerFromBases(List<String> scratch, List<String> alpha, String deleted, String notebook)
            throws Exception {
        // Bases were saved before the local hash was forced to differ.
        // The crash test calls this before any converge, after forceBaseMismatch changed the hash.
        // Rebuild bases by reading the files the mismatch wrote? forceBaseMismatch appends a blank
        // page, so the saved copy must be taken before that. This method is only used after
        // forceBaseMismatch, so hashes come from savedBases filled by forceBaseMismatch.
        JSONObject scratchRow = row(null, savedHash(null), scratch);
        JSONObject alphaRow = row(notebook, savedHash(notebook), alpha);
        JSONArray logs = new JSONArray().put(scratchRow).put(alphaRow);
        return new JSONObject().put("logs", logs).put("deleted", new JSONArray().put(deleted));
    }

    private void forceBaseMismatch(String notebookId) throws Exception {
        String sheet = NotebookPaper.sheetId(notebookId);
        savedBases.put(sheet, new InkFileStore(device.inkDir()).readLog(sheet));
        device.repo.createPage(notebookId);
        device.repo.awaitInkWrites();
    }

    private void reinstallSavedBases(String notebookId) throws Exception {
        for (String sheet : List.of(NotebookPaper.sheetId(null), notebookId)) {
            byte[] bytes = savedBases.get(sheet);
            new InkFileStore(device.inkDir()).writeLog(sheet, bytes);
        }
        device.reopen();
        device.ensureReady();
        device.ensureReady(notebookId);
    }

    private String savedHash(String notebookId) {
        return InkFileStore.sha256(savedBases.get(NotebookPaper.sheetId(notebookId)));
    }

    private byte[] blob(String hash) throws IOException {
        for (byte[] bytes : savedBases.values()) {
            if (hash.equals(InkFileStore.sha256(bytes))) {
                return bytes;
            }
        }
        throw new IOException("missing base " + hash);
    }

    private int countOps(JSONObject answer) throws Exception {
        int[] ops = {0};
        PageOrderConverge.afterOp = () -> ops[0]++;
        PageOrderConverge.apply(device.repo, answer, this::blob);
        PageOrderConverge.afterOp = null;
        return ops[0];
    }

    private int applyCounting(JSONObject answer) throws Exception {
        int[] ops = {0};
        PageOrderConverge.afterOp = () -> ops[0]++;
        PageOrderConverge.apply(device.repo, answer, hash -> {
            throw new IOException("base hash already matches; blob fetch " + hash);
        });
        PageOrderConverge.afterOp = null;
        return ops[0];
    }

    private JSONObject answer(List<JSONObject> logs, List<String> deleted) throws Exception {
        JSONArray array = new JSONArray();
        for (JSONObject log : logs) {
            array.put(log);
        }
        JSONArray gone = new JSONArray();
        for (String id : deleted) {
            gone.put(id);
        }
        return new JSONObject().put("logs", array).put("deleted", gone);
    }

    private JSONObject target(String notebookId, List<String> pageIds) throws Exception {
        String sheet = NotebookPaper.sheetId(notebookId);
        device.repo.openSheetForConverge(notebookId);
        device.repo.awaitInkWrites();
        return row(notebookId, device.repo.localInkLogHash(sheet), pageIds);
    }

    private static JSONObject row(String notebookId, String hash, List<String> pageIds) throws Exception {
        JSONArray ids = new JSONArray();
        for (String id : pageIds) {
            ids.put(id);
        }
        return new JSONObject()
                .put("log_id", NotebookPaper.sheetId(notebookId))
                .put("notebook_id", notebookId == null ? JSONObject.NULL : notebookId)
                .put("base_hash", hash)
                .put("page_ids", ids);
    }

    private ArrayList<String> scratchPages(int count) {
        device.ensureReady();
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Board page = device.repo.createPage(null);
            TestInk.draw(page, 10f + i);
            device.repo.saveInk(page);
            ids.add(page.id);
        }
        return ids;
    }

    private ArrayList<String> notebookPages(String notebookId, int count) {
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Board page = device.repo.createPage(notebookId);
            TestInk.draw(page, 20f + i);
            device.repo.saveInk(page);
            ids.add(page.id);
        }
        return ids;
    }

    private Map<String, Integer> strokeCounts(String notebookId) throws Exception {
        device.repo.awaitInkWrites();
        byte[] bytes = new InkFileStore(device.inkDir()).readLog(NotebookPaper.sheetId(notebookId));
        HashMap<String, Integer> counts = new HashMap<>();
        if (bytes == null || bytes.length == 0) {
            return counts;
        }
        NotebookPaper paper = NotebookPaper.replay(bytes);
        for (int i = 0; i < paper.sliceCount(); i++) {
            counts.put(paper.sliceId(i), 0);
        }
        for (var stroke : paper.strokes()) {
            if (stroke.points.isEmpty()) {
                continue;
            }
            int slice = paper.sliceIndexAt(stroke.points.get(0).y);
            if (slice >= 0) {
                String id = paper.sliceId(slice);
                counts.put(id, counts.get(id) + 1);
            }
        }
        return counts;
    }

    private void assertStrokes(Map<String, Integer> before, List<String> deleted) throws Exception {
        HashSet<String> gone = new HashSet<>(deleted);
        for (String notebook : notebooks()) {
            Map<String, Integer> now = strokeCounts(notebook);
            for (Map.Entry<String, Integer> entry : now.entrySet()) {
                if (gone.contains(entry.getKey())) {
                    fail("deleted page kept strokes " + entry.getKey());
                }
                assertEquals("strokes moved off " + entry.getKey(), before.get(entry.getKey()), entry.getValue());
            }
        }
    }

    private List<String> notebooks() {
        ArrayList<String> ids = new ArrayList<>();
        ids.add(null);
        for (BoardRepository.NotebookInfo info : device.repo.notebooks()) {
            ids.add(info.id());
        }
        return ids;
    }

    private boolean onAnyDisk(String pageId) throws Exception {
        for (String notebook : notebooks()) {
            List<String> ids = device.repo.diskPageIds(NotebookPaper.sheetId(notebook));
            if (ids != null && ids.contains(pageId)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, byte[]> snapshotBlobs() throws Exception {
        device.repo.awaitInkWrites();
        HashMap<String, byte[]> blobs = new HashMap<>();
        InkFileStore ink = new InkFileStore(device.inkDir());
        for (String notebook : notebooks()) {
            byte[] bytes = ink.readLog(NotebookPaper.sheetId(notebook));
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            blobs.put(InkFileStore.sha256(bytes), bytes);
        }
        return blobs;
    }

    private SyncEngine engine() {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(), "", "ya29.test-access", "t@example.com", "sub", true,
                "device-converge");
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private TinyServer claimServer(Claim claim) throws IOException {
        return new TinyServer((path, body, raw) -> {
            if (path.startsWith("/healthz")) {
                return json(200, "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
            }
            if (path.startsWith("/sync/claim-writer")) {
                return claim.respond(body);
            }
            if (path.startsWith("/sync/pull")) {
                return json(200, "{\"cursor\":1,\"has_more\":false,\"notebooks\":[],\"boards\":[],\"logs\":[],\"links\":[],\"blobs\":{}}");
            }
            if (path.startsWith("/sync/push")) {
                return json(200, applied(body));
            }
            if (path.startsWith("/web/writer")) {
                return json(200, "{\"device_id\":\"device-converge\",\"device_label\":\"Boox\",\"claimed_at\":1}");
            }
            return json(200, "{\"ok\":true,\"logs\":[]}");
        });
    }

    private static TinyServer.Response json(int code, String body) {
        return new TinyServer.Response(code, body.getBytes(StandardCharsets.UTF_8), "application/json");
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
            results.put(new JSONObject().put("entity", entity)
                    .put("id", rows.getJSONObject(i).getString("id")).put("status", "applied").put("rev", 1));
        }
    }

    private interface Claim {
        TinyServer.Response respond(String body) throws Exception;
    }

    private static final class TinyServer implements AutoCloseable {
        record Response(int code, byte[] body, String type) {}

        interface Handler {
            Response respond(String path, String body, byte[] raw) throws Exception;
        }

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
                        byte[] raw = in.readNBytes(length);
                        String path = requestLine.split(" ")[1];
                        Response res;
                        try {
                            res = handler.respond(path, new String(raw, StandardCharsets.UTF_8), raw);
                        } catch (Exception e) {
                            e.printStackTrace();
                            res = json(500, e.toString());
                        }
                        OutputStream out = client.getOutputStream();
                        String status = res.code == 200 ? "200 OK" : res.code + " Error";
                        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + res.type
                                + "\r\nContent-Length: " + res.body.length + "\r\nConnection: close\r\n\r\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.write(res.body);
                        out.flush();
                    } catch (Exception e) {
                        if (!socket.isClosed()) {
                            e.printStackTrace();
                        }
                    }
                }
            }, "converge-tiny");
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
