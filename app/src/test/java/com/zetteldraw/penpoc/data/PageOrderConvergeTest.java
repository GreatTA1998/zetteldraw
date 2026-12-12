package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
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
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private boolean committed;
    private long committedRev = -1L;

    @Before
    public void setUp() throws Exception {
        device = new Device("converge", tmp.newFolder("converge"), 40_000L);
        device.repo.markSynced(device.clock.get());
        committed = false;
        committedRev = -1L;
        SyncEngine.convergeHeld = 0;
        SyncEngine.convergePeak = 0;
        SyncEngine.convergeSnapshots = 0;
    }

    @After
    public void tearDown() {
        SyncEngine.afterConvergeOp = null;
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
            if (i % 3 != 0) deleted.add(ids.get(i));
            else kept.add(ids.get(i));
        }
        JSONObject answer = answer(List.of(target(null, kept, ids)), deleted);
        Snap before = snap();
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        assertEquals(kept, sidecarIds(null));
        before.assertSame(snap());
        assertEquals(1, device.repo.createLink(kept.get(0), kept.get(1)) == null ? 0 : 1);
        install(answer);
        assertEquals(kept, diskIds(null));
        assertStrokes(strokes, deleted);
        assertTrue(SyncEngine.convergePeak <= 2);
    }

    @Test
    public void reverseUsesLongestSubsequenceMoves() throws Exception {
        ArrayList<String> ids = scratchPages(12);
        Map<String, Integer> strokes = strokeCounts(null);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        assertEquals(1, SyncEngine.longestKept(desired, ids).size());
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        assertEquals(desired, sidecarIds(null));
        assertEquals(ids, diskIds(null));
        install(answer);
        assertEquals(desired, diskIds(null));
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
                List.of(target(null, wantScratch, scratch), target(a, wantAlpha, alpha), target(b, wantBeta, beta)),
                List.of(deleted));
        device.repo.createLink(deleted, scratch.get(0));
        Snap before = snap();
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        assertEquals(1, device.repo.linksTouching(deleted).size());
        assertEquals(wantScratch, sidecarIds(null));
        assertEquals(wantAlpha, sidecarIds(a));
        assertEquals(wantBeta, sidecarIds(b));
        before.assertSame(snap());
        assertTrue(SyncEngine.convergePeak <= 2);
        install(answer);
        assertEquals(wantScratch, diskIds(null));
        assertEquals(wantAlpha, diskIds(a));
        assertEquals(wantBeta, diskIds(b));
        assertStrokes(strokes, List.of(deleted));
        assertFalse(onAnyDisk(deleted));
        assertTrue(device.repo.linksTouching(deleted).isEmpty());
    }

    @Test
    public void openSheetStagesFromSnapshot() throws Exception {
        ArrayList<String> ids = scratchPages(4);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        device.ensureReady();
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        SyncEngine.convergeSnapshots = 0;
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        assertTrue(SyncEngine.convergeSnapshots >= 1);
        assertEquals(ids, diskIds(null));
        assertEquals(desired, sidecarIds(null));
    }

    @Test
    public void refusedClaimDeletesStagingAndChangesNothingElse() throws Exception {
        ArrayList<String> ids = scratchPages(5);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        Snap before = snap();
        server = handBack(answer, 7L, body -> json(403,
                "{\"error\":\"not_live_writer\",\"message\":\"Cancel — return lease to Boox\"}"));
        SyncEngine.Result result = engine().run();
        assertTrue(result.blockedAsNonWriter);
        assertEquals("Cancel — return lease to Boox", result.writerBlockMessage);
        before.assertSame(snap());
        assertFalse(device.repo.inkFiles().manifestFile().isFile());
        assertFalse(device.repo.inkFiles().sidecar(NotebookPaper.sheetId(null)).isFile());
        assertEquals(ids, diskIds(null));
    }

    @Test
    public void otherDeviceWinDeletesStaging() throws Exception {
        ArrayList<String> ids = scratchPages(4);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        Snap before = snap();
        server = handBack(answer, 8L, body -> json(403,
                "{\"error\":\"not_live_writer\",\"message\":\"Another device is the live writer.\"}"));
        SyncEngine.Result result = engine().run();
        assertTrue(result.blockedAsNonWriter);
        before.assertSame(snap());
        assertEquals(ids, diskIds(null));
        assertFalse(device.repo.inkFiles().sidecar(NotebookPaper.sheetId(null)).isFile());
    }

    @Test
    public void noAnswerKeepsStagingUntilAlreadyInstalls() throws Exception {
        ArrayList<String> ids = scratchPages(5);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        AtomicBoolean silent = new AtomicBoolean(true);
        server = handBack(answer, 9L, body -> {
            if (silent.get()) {
                return json(503, "{\"error\":\"unavailable\"}");
            }
            return json(200, "{\"ok\":true,\"status\":\"already\",\"converged_rev\":9}");
        });
        try {
            engine().run();
            fail("no answer should fail the sync");
        } catch (IOException expected) {
            assertTrue(device.repo.inkFiles().manifestFile().isFile());
            assertEquals(ids, diskIds(null));
            assertEquals(desired, sidecarIds(null));
        }
        silent.set(false);
        SyncEngine.Result result = engine().run();
        assertEquals("already", result.claimStatus);
        assertEquals(desired, diskIds(null));
    }

    @Test
    public void alreadyWithConvergedRevInstalls() throws Exception {
        ArrayList<String> ids = scratchPages(4);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        answer.put("page_order_rev", 11L);
        server = handBack(answer, 11L, body -> json(200, "{\"ok\":true,\"status\":\"already\",\"converged_rev\":11}"));
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        assertEquals(ids, diskIds(null));
        SyncEngine.Result result = engine().run();
        assertEquals("already", result.claimStatus);
        assertEquals(desired, diskIds(null));
    }

    @Test
    public void unknownPrimaryIsShelvedBeforeInstall() throws Exception {
        ArrayList<String> ids = scratchPages(3);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        JSONObject answer = answer(List.of(target(null, desired, ids)), List.of());
        SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
        String sheet = NotebookPaper.sheetId(null);
        byte[] base = device.repo.localLogBytes(sheet);
        NotebookPaper extra = NotebookPaper.replay(base);
        extra.appendBlankPage();
        byte[] newer = extra.bytes();
        device.repo.inkFiles().writeLog(sheet, newer);
        device.reopen();
        install(answer);
        assertEquals(desired, diskIds(null));
        boolean shelved = false;
        for (NotebookLogEntity row : device.db.dao().conflictLogCopies()) {
            if (sheet.equals(row.conflictOf) && InkFileStore.sha256(newer).equals(row.inkHash)) shelved = true;
        }
        assertTrue(shelved);
    }

    @Test
    public void damagedBasesFailBeforeAnyWrite() throws Exception {
        ArrayList<String> ids = scratchPages(3);
        String sheet = NotebookPaper.sheetId(null);
        byte[] good = device.repo.localLogBytes(sheet);
        assertV3(ids, torn(good));
        assertV3(ids, unknownOp(good));
        byte[] dup = duplicate(good, ids.get(0));
        assertV3(ids, dup);
        assertEquals(InkFileStore.sha256(dup), InkFileStore.sha256(device.repo.localLogBytes(sheet)));
        assertFalse(device.repo.inkFiles().sidecar(sheet).isFile());
    }

    @Test
    public void answerThatDropsAPageFailsConservation() throws Exception {
        ArrayList<String> ids = scratchPages(3);
        ArrayList<String> dropped = new ArrayList<>(ids);
        dropped.remove(0);
        JSONObject answer = answer(List.of(target(null, dropped, ids)), List.of());
        try {
            SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
            fail("V2 should refuse a dropped page");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("drops or repeats"));
        }
        assertEquals(ids, diskIds(null));
        assertFalse(device.repo.inkFiles().sidecar(NotebookPaper.sheetId(null)).isFile());
    }

    @Test
    public void crashAfterEveryStepRerunsToTheSameLists() throws Exception {
        Fixture fixture = fixture();
        int ops = countSteps(fixture.answer, 21L);
        assertTrue(ops > 2);
        for (int stop = 1; stop <= ops; stop++) {
            resetDevice();
            fixture = fixture();
            if (server != null) server.close();
            committed = false;
            server = handBack(fixture.answer, 21L, body -> json(200,
                    "{\"ok\":true,\"status\":\"claimed\",\"converged_rev\":21}"));
            int[] seen = {0};
            int limit = stop;
            SyncEngine.afterConvergeOp = () -> {
                if (++seen[0] == limit) throw new RuntimeException("crash");
            };
            try {
                engine().run();
                fail("crash " + stop + " did not fire");
            } catch (RuntimeException e) {
                assertEquals("crash", e.getMessage());
            }
            SyncEngine.afterConvergeOp = null;
            device.reopen();
            engine().run();
            assertEquals(fixture.wantScratch, diskIds(null));
            assertEquals(fixture.wantAlpha, diskIds(fixture.notebook));
            assertFalse(onAnyDisk(fixture.deleted));
        }
    }

    @Test
    public void claimPullsThenStagesThenInstallsOnConvergedRev() throws Exception {
        ArrayList<String> ids = scratchPages(5);
        ArrayList<String> desired = new ArrayList<>(ids);
        Collections.reverse(desired);
        String deleted = ids.get(0);
        desired.remove(deleted);
        JSONObject converge = answer(List.of(target(null, desired, ids)), List.of(deleted));
        long rev = 44L;
        converge.put("status", "converge_required");
        converge.put("page_order_rev", rev);
        AtomicInteger claims = new AtomicInteger();
        server = new TinyServer((path, body, raw) -> {
            if (path.startsWith("/healthz")) {
                return json(200, "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
            }
            if (path.startsWith("/sync/claim-writer")) {
                JSONObject req = new JSONObject(body);
                assertEquals(2, req.getInt("page_order"));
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
                assertEquals(ids, diskIds(null));
                assertEquals(desired, sidecarIds(null));
                return json(200, "{\"ok\":true,\"status\":\"claimed\",\"converged_rev\":44}");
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
        assertEquals(desired, diskIds(null));
    }

    @Test
    public void oldServerIgnoresPageOrderAndClaims() throws Exception {
        scratchPages(2);
        List<String> before = diskIds(null);
        server = claimServer(body -> {
            assertEquals(2, new JSONObject(body).getInt("page_order"));
            return json(200, "{\"ok\":true,\"status\":\"already\"}");
        });
        SyncEngine.Result result = engine().run();
        assertEquals("already", result.claimStatus);
        assertEquals(before, diskIds(null));
    }

    @Test
    public void oldVersionRefusalKeepsTheUpdateMessage() throws Exception {
        scratchPages(1);
        String message = "Update Zetteldraw to finish this Hand back, or discard the web page edits on zetteldraw.com.";
        server = claimServer(body -> {
            assertEquals(2, new JSONObject(body).getInt("page_order"));
            return new TinyServer.Response(403,
                    ("{\"error\":\"not_live_writer\",\"message\":\"" + message + "\"}")
                            .getBytes(StandardCharsets.UTF_8),
                    "application/json");
        });
        SyncEngine.Result result = engine().run();
        assertTrue(result.blockedAsNonWriter);
        assertEquals(message, result.writerBlockMessage);
    }

    @Test
    public void deterministicFailureShowsTheReasonAndDoesNotRestage() throws Exception {
        ArrayList<String> ids = scratchPages(3);
        ArrayList<String> dropped = new ArrayList<>(ids);
        dropped.remove(0);
        JSONObject answer = answer(List.of(target(null, dropped, ids)), List.of());
        answer.put("status", "converge_required");
        answer.put("page_order_rev", 5L);
        AtomicInteger claims = new AtomicInteger();
        server = claimServer(body -> {
            claims.incrementAndGet();
            return json(200, answer.toString());
        });
        SyncEngine engine = engine();
        SyncEngine.Result first = engine.run();
        assertTrue(first.blockedAsNonWriter);
        assertTrue(first.writerBlockMessage.startsWith("Can't apply the web page edits:"));
        assertTrue(first.writerBlockMessage.contains("Discard them on zetteldraw.com"));
        assertEquals(ids, diskIds(null));
        SyncEngine.Result second = engine.run();
        assertTrue(second.writerBlockMessage.startsWith("Can't apply the web page edits:"));
        assertEquals(2, claims.get());
        assertFalse(device.repo.inkFiles().sidecar(NotebookPaper.sheetId(null)).isFile());
    }

    private Fixture fixture() throws Exception {
        ArrayList<String> scratch = scratchPages(6);
        String a = device.repo.createNotebook("alpha").id();
        device.ensureReady(a);
        ArrayList<String> alpha = notebookPages(a, 4);
        String deleted = scratch.get(2);
        ArrayList<String> wantScratch = new ArrayList<>(List.of(alpha.get(3), scratch.get(5), scratch.get(0)));
        ArrayList<String> wantAlpha = new ArrayList<>(List.of(
                scratch.get(4), scratch.get(1), alpha.get(1), alpha.get(2), alpha.get(0), scratch.get(3)));
        JSONObject answer = answer(
                List.of(target(null, wantScratch, scratch), target(a, wantAlpha, alpha)),
                List.of(deleted));
        return new Fixture(a, deleted, wantScratch, wantAlpha, answer);
    }

    private record Fixture(String notebook, String deleted, List<String> wantScratch,
                           List<String> wantAlpha, JSONObject answer) {}

    private int countSteps(JSONObject answer, long rev) throws Exception {
        int[] ops = {0};
        server = handBack(answer, rev, body -> json(200,
                "{\"ok\":true,\"status\":\"claimed\",\"converged_rev\":" + rev + "}"));
        SyncEngine.afterConvergeOp = () -> ops[0]++;
        engine().run();
        SyncEngine.afterConvergeOp = null;
        return ops[0];
    }

    private void resetDevice() throws Exception {
        device.close();
        device = new Device("converge", tmp.newFolder(), 40_000L);
        device.repo.markSynced(device.clock.get());
        committed = false;
    }

    private void install(JSONObject answer) throws Exception {
        long rev = answer.optLong("page_order_rev", 1L);
        server = handBack(answer, rev, body -> json(200,
                "{\"ok\":true,\"status\":\"claimed\",\"converged_rev\":" + rev + "}"));
        engine().run();
    }

    private void assertV3(List<String> ids, byte[] bytes) throws Exception {
        String sheet = NotebookPaper.sheetId(null);
        device.repo.inkFiles().writeLog(sheet, bytes);
        ArrayList<String> changed = new ArrayList<>(ids);
        java.util.Collections.reverse(changed);
        JSONObject row = target(null, changed, ids);
        String hash = InkFileStore.sha256(bytes);
        row.put("base_hash", hash);
        row.getJSONObject("head").put("ink_hash", hash);
        JSONObject answer = answer(List.of(row), List.of());
        answer.put("page_order_rev", 3L);
        try {
            SyncEngine.stagePageOrder(device.repo, answer, this::missingBlob);
            fail("V3 accepted a damaged base");
        } catch (IOException expected) {
            assertFalse(device.repo.inkFiles().sidecar(sheet).isFile());
        }
    }

    private static byte[] torn(byte[] good) {
        byte[] cut = new byte[good.length - 3];
        System.arraycopy(good, 0, cut, 0, cut.length);
        return cut;
    }

    private static byte[] unknownOp(byte[] good) {
        byte[] copy = java.util.Arrays.copyOf(good, good.length + 5);
        copy[good.length] = 99;
        return copy;
    }

    private byte[] duplicate(byte[] good, String id) throws Exception {
        NotebookPaper paper = NotebookPaper.replay(good);
        paper.appendBlankPage(id);
        return paper.bytes();
    }

    private byte[] missingBlob(String hash) throws IOException {
        throw new IOException("base hash already matches; blob fetch " + hash);
    }

    private JSONObject answer(List<JSONObject> logs, List<String> deleted) throws Exception {
        JSONArray array = new JSONArray();
        for (JSONObject log : logs) array.put(log);
        JSONArray gone = new JSONArray();
        for (String id : deleted) gone.put(id);
        return new JSONObject().put("logs", array).put("deleted", gone).put("page_order_rev", 1L);
    }

    private JSONObject target(String notebookId, List<String> pageIds, List<String> baseIds) throws Exception {
        String sheet = NotebookPaper.sheetId(notebookId);
        byte[] bytes = device.repo.localLogBytes(sheet);
        String hash = InkFileStore.sha256(bytes);
        JSONArray ids = new JSONArray();
        for (String id : pageIds) ids.put(id);
        JSONArray bases = new JSONArray();
        for (String id : baseIds) bases.put(id);
        JSONObject head = new JSONObject()
                .put("id", sheet)
                .put("notebook_id", notebookId == null ? JSONObject.NULL : notebookId)
                .put("ink_hash", hash)
                .put("ink_bytes", bytes.length)
                .put("slice_height", Device.PAGE)
                .put("created_at", 1)
                .put("updated_at", 1)
                .put("rev", 4);
        return new JSONObject()
                .put("log_id", sheet)
                .put("notebook_id", notebookId == null ? "scratchpad" : notebookId)
                .put("base_hash", hash)
                .put("base_page_ids", bases)
                .put("page_ids", ids)
                .put("head", head);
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

    private ArrayList<String> diskIds(String notebookId) throws Exception {
        return idsOf(device.repo.localLogBytes(NotebookPaper.sheetId(notebookId)));
    }

    private ArrayList<String> sidecarIds(String notebookId) throws Exception {
        File file = device.repo.inkFiles().sidecar(NotebookPaper.sheetId(notebookId));
        return idsOf(Files.readAllBytes(file.toPath()));
    }

    private static ArrayList<String> idsOf(byte[] bytes) throws Exception {
        NotebookPaper paper = NotebookPaper.replay(bytes);
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < paper.sliceCount(); i++) ids.add(paper.sliceId(i));
        return ids;
    }

    private Map<String, Integer> strokeCounts(String notebookId) throws Exception {
        byte[] bytes = device.repo.localLogBytes(NotebookPaper.sheetId(notebookId));
        HashMap<String, Integer> counts = new HashMap<>();
        if (bytes == null || bytes.length == 0) return counts;
        NotebookPaper paper = NotebookPaper.replay(bytes);
        for (int i = 0; i < paper.sliceCount(); i++) counts.put(paper.sliceId(i), 0);
        for (var stroke : paper.strokes()) {
            if (stroke.points.isEmpty()) continue;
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
                if (gone.contains(entry.getKey())) fail("deleted page kept strokes " + entry.getKey());
                assertEquals("strokes moved off " + entry.getKey(), before.get(entry.getKey()), entry.getValue());
            }
        }
    }

    private List<String> notebooks() {
        ArrayList<String> ids = new ArrayList<>();
        ids.add(null);
        for (BoardRepository.NotebookInfo info : device.repo.notebooks()) ids.add(info.id());
        return ids;
    }

    private boolean onAnyDisk(String pageId) throws Exception {
        for (String notebook : notebooks()) {
            byte[] bytes = device.repo.localLogBytes(NotebookPaper.sheetId(notebook));
            if (bytes != null && bytes.length > 0 && idsOf(bytes).contains(pageId)) return true;
        }
        return false;
    }

    private Snap snap() throws Exception {
        return new Snap(device);
    }

    private SyncEngine engine() {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(), "", "ya29.test-access", "t@example.com", "sub", true,
                "device-converge");
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private TinyServer handBack(JSONObject answer, long rev, AfterStage after) throws Exception {
        JSONObject body = new JSONObject(answer.toString());
        body.put("status", "converge_required");
        body.put("page_order_rev", rev);
        AtomicInteger claims = new AtomicInteger();
        return new TinyServer((path, req, raw) -> {
            if (path.startsWith("/healthz")) {
                return json(200, "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}");
            }
            if (path.startsWith("/sync/claim-writer")) {
                JSONObject claim = new JSONObject(req);
                assertEquals(2, claim.getInt("page_order"));
                if (committed) {
                    return json(200, "{\"ok\":true,\"status\":\"already\",\"converged_rev\":" + committedRev + "}");
                }
                int n = claims.incrementAndGet();
                if (!claim.has("page_order_rev")) {
                    return json(200, body.toString());
                }
                assertEquals(rev, claim.getLong("page_order_rev"));
                TinyServer.Response response = after.respond(req);
                if (response.code == 200) {
                    committed = true;
                    committedRev = rev;
                }
                return response;
            }
            if (path.startsWith("/sync/pull")) {
                return json(200, "{\"cursor\":1,\"has_more\":false,\"notebooks\":[],\"boards\":[],\"logs\":[],\"links\":[],\"blobs\":{}}");
            }
            if (path.startsWith("/sync/push")) {
                return json(200, applied(req));
            }
            if (path.startsWith("/web/writer")) {
                return json(200, "{\"device_id\":\"device-converge\",\"device_label\":\"Boox\",\"claimed_at\":1}");
            }
            return json(200, "{\"ok\":true,\"logs\":[]}");
        });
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
        if (rows == null) return;
        for (int i = 0; i < rows.length(); i++) {
            results.put(new JSONObject().put("entity", entity)
                    .put("id", rows.getJSONObject(i).getString("id")).put("status", "applied").put("rev", 1));
        }
    }

    private interface Claim {
        TinyServer.Response respond(String body) throws Exception;
    }

    private interface AfterStage {
        TinyServer.Response respond(String body) throws Exception;
    }

    private static final class Snap {
        final Map<String, String> logs = new HashMap<>();
        final int outbox;
        final List<String> links = new ArrayList<>();
        final Map<String, String> mirror = new HashMap<>();

        Snap(Device device) throws Exception {
            outbox = device.repo.outboxSize();
            for (NotebookLogEntity row : device.db.dao().liveNotebookLogs()) {
                logs.put(row.id, row.inkHash + ":" + row.inkBytes + ":" + row.rev);
            }
            File ink = device.inkDir();
            File[] files = ink.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.getName().endsWith(".zdl")) {
                        logs.put("file:" + file.getName(), InkFileStore.sha256File(file));
                    }
                }
            }
            walk(device.mirrorDir(), "", mirror);
        }

        void assertSame(Snap other) {
            assertEquals(logs, other.logs);
            assertEquals(outbox, other.outbox);
            assertEquals(mirror, other.mirror);
        }

        private static void walk(File dir, String prefix, Map<String, String> out) throws Exception {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File file : files) {
                String name = prefix + file.getName();
                if (file.isDirectory()) walk(file, name + "/", out);
                else out.put(name, InkFileStore.sha256File(file));
            }
        }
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
                        } catch (Throwable e) {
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
