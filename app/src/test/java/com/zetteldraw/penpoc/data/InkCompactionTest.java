package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.OutboxEntry;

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
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compact &amp; back-up: the sidecar must replay to the same ink, the cloud
 * must hold exactly the bytes that go live, and the live {@code .zdl} must
 * stay untouched on every failure or race.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class InkCompactionTest {
    private static final String PREFIX = "device/20260101T000000Z";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device a;
    private final List<String> progress = new ArrayList<>();

    /** In-memory cloud: name → bytes. Optional hook runs mid-upload (race tests). */
    private static final class Cloud implements InkCompaction.Uploader {
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        Runnable duringUpload;
        IOException fail;

        @Override
        public void upload(String name, byte[] bytes, String sha256) throws IOException {
            if (duringUpload != null) {
                duringUpload.run();
            }
            if (fail != null) {
                throw fail;
            }
            assertEquals(InkFileStore.sha256(bytes), sha256);
            objects.put(name, bytes.clone());
        }
    }

    @Before
    public void setUp() throws Exception {
        a = new Device("a", tmp.newFolder("a"), 1_800_000_000_000L);
        a.ensureReady();
    }

    @After
    public void tearDown() {
        a.close();
    }

    @Test
    public void compactsLiveScratchpadKeepsInkAndFutureAppendsLandAfterTheNewEnd() throws Exception {
        Board page = fatScratchpad();
        NotebookPaper paper = page.paper;
        byte[] fat = readLog(null);
        List<InkRenderer.InkStroke> inkBefore = new ArrayList<>(paper.strokes());
        int slicesBefore = paper.sliceCount();

        Cloud cloud = new Cloud();
        InkCompaction.Report r = a.repo.compactAndBackUp(cloud, PREFIX, progress::add);

        assertTrue(r.problems.toString(), r.problems.isEmpty());
        assertEquals(1, r.total);
        assertEquals(1, r.backedUp);
        assertEquals(fat.length, r.before);
        assertTrue("compacted must be shorter: " + r.before + " → " + r.after, r.after < r.before);

        byte[] disk = readLog(null);
        assertEquals(r.after, disk.length);
        assertArrayEquals("paper adopted the compacted log", disk, paper.bytes());
        String sheetId = NotebookPaper.sheetId(null);
        String sha = InkFileStore.sha256(disk);
        assertArrayEquals("cloud holds the bytes that went live",
                disk, cloud.objects.get(PREFIX + "/" + sheetId + "-" + sha + ".zdl"));
        assertNotNull(cloud.objects.get(PREFIX + "/manifest.json"));
        assertNoSidecars();

        // Same ink and structure from a cold replay of the compacted disk file.
        NotebookPaper replayed = NotebookPaper.replay(disk);
        assertEquals(slicesBefore, replayed.sliceCount());
        TestInk.assertSameInk(inkBefore, replayed.strokes());
        assertEquals(paper.lastInkedSlice(), replayed.lastInkedSlice());

        // Meta + outbox follow the new body (regular sync pushes the compacted log).
        NotebookLogEntity row = a.db.dao().notebookLog(sheetId);
        assertEquals(sha, row.inkHash);
        assertEquals(disk.length, row.inkBytes);
        assertNotNull(a.db.dao().outbox(OutboxEntry.LOG, sheetId));

        // The next pen-up appends after the compacted end — no fat-log suffix.
        TestInk.draw(page, 300f);
        a.repo.saveInk(page);
        byte[] afterDraw = readLog(null);
        assertArrayEquals(paper.bytes(), afterDraw);
        assertEquals(inkBefore.size() + 1, NotebookPaper.replay(afterDraw).strokes().size());
        assertTrue(progress.get(0).startsWith("Compacting Scratchpad"));
    }

    @Test
    public void uploadFailureLeavesDiskPaperAndSidecarAlone() throws Exception {
        Board page = fatScratchpad();
        byte[] fat = readLog(null);
        Cloud cloud = new Cloud();
        cloud.fail = new IOException("upload -> 503");

        InkCompaction.Report r = a.repo.compactAndBackUp(cloud, PREFIX, progress::add);

        assertEquals(0, r.backedUp);
        assertEquals(1, r.problems.size());
        assertTrue(r.problems.get(0), r.problems.get(0).contains("503"));
        assertArrayEquals(fat, readLog(null));
        assertArrayEquals(fat, page.paper.bytes());
        assertTrue(cloud.objects.isEmpty());
        assertNoSidecars();
    }

    @Test
    public void inkDrawnDuringUploadRefusesTheSwapButKeepsTheBackup() throws Exception {
        Board page = fatScratchpad();
        Cloud cloud = new Cloud();
        cloud.duringUpload = () -> {
            TestInk.draw(page, 400f);
            a.repo.saveInk(page);
            cloud.duringUpload = null;
        };

        InkCompaction.Report r = a.repo.compactAndBackUp(cloud, PREFIX, progress::add);

        assertEquals(1, r.backedUp);
        assertEquals(1, r.problems.size());
        assertTrue(r.problems.get(0), r.problems.get(0).contains("changed while compacting"));
        assertEquals("not compacted", r.before, r.after);
        byte[] disk = readLog(null);
        assertArrayEquals("live log kept its new stroke", page.paper.bytes(), disk);
        assertTrue(disk.length > r.before);
        assertNoSidecars();
        assertEquals(2, cloud.objects.size());
    }

    @Test
    public void closedNotebookCompactsFromDiskAndOpensToTheSameInk() throws Exception {
        String notebookId = a.repo.createNotebook("Closed").id();
        a.ensureReady(notebookId);
        Board page = a.repo.createPage(notebookId);
        TestInk.draw(page, 10f);
        TestInk.draw(page, 20f);
        TestInk.draw(page, 30f);
        page.paper.deleteIds(List.of(page.paper.strokes().get(1).id));
        a.repo.saveInk(page);
        List<InkRenderer.InkStroke> inkBefore = new ArrayList<>(page.paper.strokes());
        byte[] fat = readLog(notebookId);
        // Fresh repository: nothing is open, so compaction reads and swaps the disk file.
        a.reopen();

        Cloud cloud = new Cloud();
        InkCompaction.Report r = a.repo.compactAndBackUp(cloud, PREFIX, progress::add);

        assertTrue(r.problems.toString(), r.problems.isEmpty());
        assertEquals(2, r.total);
        assertEquals(2, r.backedUp);
        byte[] disk = readLog(notebookId);
        assertTrue(disk.length < fat.length);
        assertTrue(a.ensureReady(notebookId));
        TestInk.assertSameInk(inkBefore, a.repo.pages(notebookId).get(0).paper.strokes());
        assertEquals(InkFileStore.sha256(disk), a.db.dao().notebookLog(notebookId).inkHash);
        assertTrue(progress.toString(), progress.contains("Compacting Closed…"));
    }

    @Test
    public void mbIsTheUserFacingUnit() {
        // Elton's live Scratchpad from the compaction measure: "49 MB → 18 MB".
        assertEquals("49 MB", InkCompaction.mb(48_917_461L));
        assertEquals("18 MB", InkCompaction.mb(17_966_891L));
        assertEquals("2.4 MB", InkCompaction.mb(2_400_000L));
        assertEquals("0.0 MB", InkCompaction.mb(12L));
    }

    /** A Scratchpad page with erased and moved strokes: real history dead weight on disk. */
    private Board fatScratchpad() {
        Board page = a.repo.createPage(null);
        for (int i = 0; i < 20; i++) {
            TestInk.draw(page, 10f + i * 5f);
        }
        NotebookPaper paper = page.paper;
        List<String> erase = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            erase.add(paper.strokes().get(i).id);
        }
        paper.deleteIds(erase);
        paper.translate(List.of(paper.strokes().get(0).id, paper.strokes().get(1).id), 3f, 4f);
        a.tick();
        a.repo.saveInk(page);
        return page;
    }

    private byte[] readLog(String notebookId) throws IOException {
        return Files.readAllBytes(new File(a.inkDir(), NotebookPaper.sheetId(notebookId) + ".zdl").toPath());
    }

    private void assertNoSidecars() {
        for (File file : a.inkDir().listFiles()) {
            assertFalse(file.getName(), file.getName().endsWith(".tmp"));
        }
    }
}
