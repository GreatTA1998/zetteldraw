package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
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
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Move onto a notebook that is not open appends to its log on disk; the
 * result must be the log Boox's replaying Move would have produced, and
 * memory must stay a cache: evict, reopen, same pages.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ClosedNotebookMoveTest {
    private static final int PAGE = 800;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private RoomBoardRepository repo;
    private String dest;

    @Before
    public void setUp() throws Exception {
        device = new Device("a", tmp.newFolder("a"), 2_000_000L);
        repo = device.repo;
        dest = repo.createNotebook("dest").id();
        repo.ensureSheet(null, PAGE);
        repo.ensureSheet(dest, PAGE);
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void closedDestinationGetsTheSameLogAsTheReplayingMove() throws Exception {
        drawn(dest, 10f);
        drawn(dest, 20f);
        drawn(null, 30f);
        Board moving = drawn(null, 40f);
        drawn(null, 50f);
        NotebookPaper expectedDest = NotebookPaper.replay(log(dest));
        NotebookPaper expectedSource = NotebookPaper.replay(log(null));
        expectedSource.tearMoveAfter(expectedSource.indexOfSliceId(moving.id), expectedDest,
                expectedDest.sliceCount() - 1);
        assertTrue(repo.evictSheet(dest));

        assertTrue(repo.movePageToNotebook(moving.id, dest));

        assertFalse("move did not open the destination", repo.isSheetReady(dest));
        String sheetId = NotebookPaper.sheetId(dest);
        byte[] disk = log(dest);
        assertEquals(InkFileStore.sha256(disk), device.db.dao().notebookLog(sheetId).inkHash);
        assertEquals(disk.length, device.db.dao().notebookLog(sheetId).inkBytes);
        assertNotNull(device.db.dao().outbox(OutboxEntry.LOG, sheetId));
        assertSamePaper(expectedDest, NotebookPaper.replay(disk));
        assertSamePaper(expectedSource, NotebookPaper.replay(log(null)));

        repo.invalidateOpenSheet(null);
        assertTrue(repo.ensureSheet(dest, PAGE));
        assertTrue(repo.ensureSheet(null, PAGE));
        List<Board> pages = repo.pages(dest);
        assertEquals(moving.id, pages.get(pages.size() - 1).id);
        assertTrue(repo.scratchpadPages().stream().noneMatch(b -> b.id.equals(moving.id)));
    }

    @Test
    public void inkOnTheLastPageEdgeStaysThereOnBothMovePaths() throws Exception {
        Board edge = drawn(dest, 10f);
        float end = edge.paperOrigin() + edge.slicePx() - 0.005f;
        edge.paper().appendStroke(TestInk.stroke(10f, end - 22f, 12));
        repo.saveInk(edge);
        Board moving = drawn(null, 40f);
        NotebookPaper expectedDest = NotebookPaper.replay(log(dest));
        NotebookPaper expectedSource = NotebookPaper.replay(log(null));
        expectedSource.tearMoveAfter(expectedSource.indexOfSliceId(moving.id), expectedDest,
                expectedDest.sliceCount() - 1);
        assertTrue(expectedDest.strokes().stream()
                .anyMatch(s -> Math.abs(s.yAt(s.pointCount() - 1) - end) < 0.001f));
        assertTrue(repo.evictSheet(dest));

        assertTrue(repo.movePageToNotebook(moving.id, dest));

        assertFalse(repo.isSheetReady(dest));
        assertSamePaper(expectedDest, NotebookPaper.replay(log(dest)));
    }

    @Test
    public void closedSourceAndDestinationStayClosed() throws Exception {
        drawn(dest, 10f);
        Board moving = drawn(null, 40f);
        drawn(null, 50f);
        assertTrue(repo.evictSheet(dest));
        assertTrue(repo.evictSheet(null));
        assertNull(moving.paper());

        assertTrue(repo.movePageToNotebook(moving.id, dest));

        assertFalse(repo.isSheetReady(dest));
        assertFalse(repo.isSheetReady(null));
        assertEquals(moving.id, last(NotebookPaper.replay(log(dest))));
        assertTrue(NotebookPaper.replay(log(null)).indexOfSliceId(moving.id) < 0);
    }

    @Test
    public void unreadableDestinationTailTakesTheReplayingMove() throws Exception {
        drawn(dest, 10f);
        Board moving = drawn(null, 40f);
        assertTrue(repo.evictSheet(dest));
        try (FileOutputStream out = new FileOutputStream(logFile(dest), true)) {
            out.write(new byte[] {99, 0, 0, 0, 1, 7});
        }

        assertTrue(repo.movePageToNotebook(moving.id, dest));

        assertTrue("fallback opened the destination", repo.isSheetReady(dest));
        assertEquals(moving.id, last(NotebookPaper.replay(log(dest))));
    }

    @Test
    public void evictKeepsASheetWithInkNotYetOnDisk() {
        Board page = drawn(null, 10f);
        String sheetId = NotebookPaper.sheetId(null);
        repo.sheetStoreForTest().setSheetFlushHeld(sheetId, true);
        TestInk.draw(page, 60f);
        repo.saveInk(page);

        assertFalse(repo.evictSheet(null));
        assertTrue(repo.isSheetReady(null));

        repo.sheetStoreForTest().setSheetFlushHeld(sheetId, false);
        assertTrue(repo.sheetStoreForTest().flushSheetOrFalse(sheetId));
        assertTrue(repo.evictSheet(null));
        assertNull(page.paper());
    }

    @Test
    public void scanTailReadsThePageListReplayWould() throws Exception {
        drawn(dest, 10f);
        Board second = drawn(dest, 20f);
        drawn(dest, 30f);
        repo.deletePage(second.id);
        repo.commitPendingDelete();
        File file = logFile(dest);
        NotebookPaper replayed = NotebookPaper.replay(Files.readAllBytes(file.toPath()));

        NotebookPaper.Tail tail = NotebookPaper.scanTail(file);

        assertNotNull(tail);
        assertEquals(file.length(), tail.length());
        assertEquals(ids(replayed), tail.sliceIds());
        assertEquals(replayed.origin(replayed.sliceCount()), tail.origin(), 0f);

        byte[] cut = Arrays.copyOf(Files.readAllBytes(file.toPath()), (int) file.length() - 3);
        Files.write(file.toPath(), cut);
        assertNull("torn tail: the move must take the replaying path", NotebookPaper.scanTail(file));
    }

    private Board drawn(String notebookId, float x) {
        Board page = repo.createPage(notebookId);
        TestInk.draw(page, x);
        repo.saveInk(page);
        return page;
    }

    private File logFile(String notebookId) {
        return new File(device.inkDir(), NotebookPaper.sheetId(notebookId) + ".zdl");
    }

    private byte[] log(String notebookId) throws Exception {
        return Files.readAllBytes(logFile(notebookId).toPath());
    }

    private static String last(NotebookPaper paper) {
        return paper.sliceId(paper.sliceCount() - 1);
    }

    private static List<String> ids(NotebookPaper paper) {
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < paper.sliceCount(); i++) {
            ids.add(paper.sliceId(i));
        }
        return ids;
    }

    private static void assertSamePaper(NotebookPaper expected, NotebookPaper actual) {
        assertEquals(ids(expected), ids(actual));
        for (int i = 0; i < expected.sliceCount(); i++) {
            assertEquals(expected.origin(i), actual.origin(i), 0f);
        }
        TestInk.assertSameInk(expected.strokes(), actual.strokes());
    }
}
