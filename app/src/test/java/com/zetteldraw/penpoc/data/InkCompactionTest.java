package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import java.util.List;

/**
 * Compact: the sidecar must replay to the same ink, and the live {@code .zdl}
 * must stay untouched when the log changed or the swap is refused.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class InkCompactionTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device a;
    private final List<String> progress = new ArrayList<>();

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

        InkCompaction.Report r = a.repo.compact(progress::add);

        assertTrue(r.problems.toString(), r.problems.isEmpty());
        assertEquals(1, r.total);
        assertEquals(1, r.compacted);
        assertEquals(fat.length, r.before);
        assertTrue("compacted must be shorter: " + r.before + " → " + r.after, r.after < r.before);

        byte[] disk = readLog(null);
        assertEquals(r.after, disk.length);
        assertArrayEquals("paper adopted the compacted log", disk, paper.bytes());
        String sheetId = NotebookPaper.sheetId(null);
        String sha = InkFileStore.sha256(disk);
        assertNoSidecars();

        NotebookPaper replayed = NotebookPaper.replay(disk);
        assertEquals(slicesBefore, replayed.sliceCount());
        TestInk.assertSameInk(inkBefore, replayed.strokes());
        assertEquals(paper.lastInkedSlice(), replayed.lastInkedSlice());

        NotebookLogEntity row = a.db.dao().notebookLog(sheetId);
        assertEquals(sha, row.inkHash);
        assertEquals(disk.length, row.inkBytes);
        assertTrue(a.db.dao().outbox(OutboxEntry.LOG, sheetId) != null);

        TestInk.draw(page, 300f);
        a.repo.saveInk(page);
        byte[] afterDraw = readLog(null);
        assertArrayEquals(paper.bytes(), afterDraw);
        assertEquals(inkBefore.size() + 1, NotebookPaper.replay(afterDraw).strokes().size());
        assertTrue(progress.get(0).startsWith("Compacting Scratchpad"));
    }

    @Test
    public void inkDrawnAfterTheSnapshotRefusesTheSwapAndKeepsTheNewStroke() throws Exception {
        Board page = fatScratchpad();
        String sheetId = NotebookPaper.sheetId(null);
        InkSheetStore.CompactStaging staged = a.repo.sheetStoreForTest().stageCompacted(sheetId);
        assertTrue(staged != null);
        byte[] beforeDraw = readLog(null);

        TestInk.draw(page, 400f);
        a.repo.saveInk(page);
        byte[] drawn = readLog(null);
        assertTrue(drawn.length > beforeDraw.length);

        boolean swapped = a.repo.sheetStoreForTest().swapCompactedLog(
                sheetId, staged.from(), staged.staged(), null);
        assertFalse(swapped);
        assertArrayEquals("live log kept its new stroke", drawn, readLog(null));
        assertArrayEquals(drawn, page.paper.bytes());
        assertTrue(staged.staged().delete() || !staged.staged().exists());
        assertNoSidecars();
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
        a.reopen();

        InkCompaction.Report r = a.repo.compact(progress::add);

        assertTrue(r.problems.toString(), r.problems.isEmpty());
        assertEquals(2, r.total);
        assertTrue("closed notebook should compact: " + r.compacted, r.compacted >= 1);
        byte[] disk = readLog(notebookId);
        assertTrue(disk.length < fat.length);
        assertTrue(a.ensureReady(notebookId));
        TestInk.assertSameInk(inkBefore, a.repo.pages(notebookId).get(0).paper.strokes());
        assertEquals(InkFileStore.sha256(disk), a.db.dao().notebookLog(notebookId).inkHash);
        assertTrue(progress.toString(), progress.contains("Compacting Closed…"));
    }

    @Test
    public void mbIsTheUserFacingUnit() {
        assertEquals("49 MB", InkCompaction.mb(48_917_461L));
        assertEquals("18 MB", InkCompaction.mb(17_966_891L));
        assertEquals("2.4 MB", InkCompaction.mb(2_400_000L));
        assertEquals("0.0 MB", InkCompaction.mb(12L));
    }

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
