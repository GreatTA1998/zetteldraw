package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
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

import java.util.ArrayList;
import java.util.List;

/**
 * Ready-path delete removes a paper slice. Sync of the delete is deferred until
 * {@link BoardRepository#commitPendingDelete} (Undo window); then the notebook
 * log outbox carries it — not a BoardEntity tombstone. Delete / Undo / commit
 * touch only the page's own open sheet, and a tear that fails leaves nothing
 * half done.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PageDeleteTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device a;
    private Device b;
    private long rev;

    @Before
    public void setUp() throws Exception {
        a = new Device("a", tmp.newFolder("a"), 1_800_000_000_000L);
        b = new Device("b", tmp.newFolder("b"), 1_800_000_500_000L);
        a.ensureReady();
        b.ensureReady();
    }

    @After
    public void tearDown() {
        a.close();
        b.close();
    }

    @Test
    public void deleteRemovesSliceAndCommitSyncs() {
        Board first = drawnScratchpadPage(a, 10f);
        Board second = drawnScratchpadPage(a, 20f);
        relay(a, b);
        b.ensureReady();
        assertEquals(2, b.repo.scratchpadPages().size());

        a.tick();
        String firstId = first.id;
        a.repo.deletePage(firstId);
        assertTrue(a.repo.scratchpadPages().get(0).paper.indexOfSliceId(firstId) < 0);
        assertEquals(List.of(second.id), inkedIds(a.repo.scratchpadPages()));
        String sheetId = NotebookPaper.sheetId(null);
        // Deferred: tear is in memory only until commit.
        assertNull(a.db.dao().outbox(OutboxEntry.LOG, sheetId));

        a.repo.commitPendingDelete();
        assertNotNull(a.db.dao().outbox(OutboxEntry.LOG, sheetId));

        relay(a, b);
        b.ensureReady();
        assertEquals(0, a.repo.outboxSize());
        assertEquals(List.of(second.id), inkedIds(b.repo.scratchpadPages()));
        assertNull(b.repo.placeOf(firstId));
    }

    @Test
    public void undoRestoresSliceWithoutSyncing() throws Exception {
        Board first = drawnScratchpadPage(a, 10f);
        Board second = drawnScratchpadPage(a, 20f);
        String firstId = first.id;
        NotebookPaper paper = first.paper;
        byte[] logBefore = paper.bytes();
        java.util.Set<String> strokeIdsBefore = paper.strokeIdSet();
        // Drawing already queued a LOG outbox; capture size so Undo must not add more.
        // Do not call placeOf here — it ensureSheet()s every notebook and queues logs.
        int outboxBefore = a.repo.outboxSize();
        assertTrue(a.repo.deletePage(firstId));
        assertTrue(paper.indexOfSliceId(firstId) < 0);
        assertEquals("deferred delete must not sync yet", outboxBefore, a.repo.outboxSize());
        assertTrue(a.repo.undoPendingDelete());
        assertEquals(List.of(firstId, second.id), inkedIds(a.repo.scratchpadPages()));
        assertEquals("Undo must not queue a new LOG", outboxBefore, a.repo.outboxSize());
        // Exact pre-tear sheet, bit for bit, and still equal to the untouched disk log.
        assertArrayEquals(logBefore, paper.bytes());
        assertArrayEquals(logBefore, java.nio.file.Files.readAllBytes(
                new java.io.File(a.inkDir(), NotebookPaper.sheetId(null) + ".zdl").toPath()));
        assertEquals(strokeIdsBefore, paper.strokeIdSet());
        assertFalse("nothing left to undo", a.repo.undoPendingDelete());
    }

    @Test
    public void deleteAndUndoTouchOnlyTheOpenSheet() {
        // Three notebooks with ink on disk, closed again: a delete elsewhere must
        // not open (read + replay) any of them — that whole-library ensure on
        // the main thread was the v171–v188 freeze.
        List<String> closed = new ArrayList<>();
        for (String title : List.of("one", "two", "three")) {
            String id = a.repo.createNotebook(title).id();
            a.ensureReady(id);
            Board page = a.repo.createPage(id);
            TestInk.draw(page, 30f);
            a.repo.saveInk(page);
            a.repo.invalidateOpenSheet(id);
            closed.add(id);
        }
        Board first = drawnScratchpadPage(a, 10f);
        drawnScratchpadPage(a, 20f);
        int replays = RoomBoardRepository.logReplays.get();

        assertTrue(a.repo.deletePage(first.id));
        assertTrue(a.repo.undoPendingDelete());
        assertTrue(a.repo.deletePage(first.id));
        a.repo.commitPendingDelete();

        assertEquals("no ink log replayed by delete / undo / commit", replays,
                RoomBoardRepository.logReplays.get());
        for (String id : closed) {
            assertFalse("notebook stayed closed: " + id, a.repo.isSheetReady(id));
        }
    }

    @Test
    public void failedTearKeepsThePageAndTheSheetUsable() {
        Board first = drawnScratchpadPage(a, 10f);
        Board second = drawnScratchpadPage(a, 20f);
        NotebookPaper paper = first.paper;
        byte[] logBefore = paper.bytes();
        // A stroke that throws mid-cut stands in for an OOM on the log append.
        TestInk.strokesOf(first).get(0).points.add(null);

        assertFalse(a.repo.deletePage(first.id));

        assertEquals(List.of(first.id, second.id), inkedIds(a.repo.scratchpadPages()));
        assertArrayEquals("paper untouched by the failed tear", logBefore, paper.bytes());
        assertFalse(a.repo.undoPendingDelete());
        // Flush was not left held: the next pen-up still reaches disk.
        long diskBefore = scratchpadLog(a).length();
        TestInk.draw(second, 40f);
        a.repo.saveInk(second);
        assertTrue(scratchpadLog(a).length() > diskBefore);
    }

    @Test
    public void structuralEditsCommitThePendingDelete() {
        Board first = drawnScratchpadPage(a, 10f);
        Board second = drawnScratchpadPage(a, 20f);
        Board third = drawnScratchpadPage(a, 30f);

        assertTrue(a.repo.deletePage(first.id));
        assertNotNull("Create page commits the delete", a.repo.createPage(null));
        assertFalse(a.repo.undoPendingDelete());
        assertEquals(List.of(second.id, third.id), inkedIds(reopenedScratchpad(a)));

        assertTrue(a.repo.deletePage(second.id));
        assertTrue("Reorder commits the delete", a.repo.placePageBefore(third.id, null, null));
        assertFalse(a.repo.undoPendingDelete());
        assertEquals(List.of(third.id), inkedIds(reopenedScratchpad(a)));
    }

    private static java.io.File scratchpadLog(Device d) {
        return new java.io.File(d.inkDir(), NotebookPaper.sheetId(null) + ".zdl");
    }

    /** Pages as a fresh open from disk sees them — proves what was committed. */
    private static List<Board> reopenedScratchpad(Device d) {
        d.repo.invalidateOpenSheet(null);
        d.ensureReady();
        return d.repo.scratchpadPages();
    }

    @Test
    public void blankPagesCanBeDeleted() {
        Board page = drawnScratchpadPage(a, 10f);
        drawnScratchpadPage(a, 20f);
        a.repo.wipePage(page.id);
        List<Board> pages = a.repo.scratchpadPages();
        assertTrue("wiped page stays as a blank in the middle", pages.get(0).isBlank());
        assertEquals(page.id, pages.get(0).id);

        a.repo.deletePage(page.id);
        a.repo.commitPendingDelete();
        pages = a.repo.scratchpadPages();
        assertEquals(1, pages.size());
        assertFalse(pages.get(0).isBlank());
        assertNull(a.repo.placeOf(page.id));
    }

    @Test
    public void deletingTheOnlyInkedPageLeavesSheetEmpty() {
        Board only = drawnScratchpadPage(a, 10f);
        assertEquals(1, a.repo.scratchpadPages().size());
        a.repo.deletePage(only.id);
        a.repo.commitPendingDelete();
        assertTrue(a.repo.scratchpadPages().isEmpty());
        assertNull(a.repo.placeOf(only.id));
    }

    @Test
    public void notebookPagesDeleteWithoutTouchingTheScratchpad() {
        Board page = drawnScratchpadPage(a, 10f);
        BoardRepository.NotebookInfo notebook = a.repo.createNotebook("gone");
        a.ensureReady(notebook.id());
        a.repo.movePageToNotebook(page.id, notebook.id());
        Board next = a.repo.createPage(notebook.id());
        TestInk.draw(next, 30f);
        a.repo.saveInk(next);
        a.repo.wipePage(page.id);
        assertEquals(2, a.repo.notebookPages(notebook.id()).size());

        a.repo.deletePage(page.id);
        a.repo.commitPendingDelete();
        List<Board> pages = a.repo.notebookPages(notebook.id());
        assertEquals(RoomBoardRepositoryTest.ids(next), RoomBoardRepositoryTest.ids(pages));
        assertTrue(a.repo.scratchpadPages().isEmpty());
        assertNotNull(a.db.dao().outbox(OutboxEntry.LOG, NotebookPaper.sheetId(notebook.id())));
        assertNull(a.repo.placeOf(page.id));
    }

    @Test
    public void nextDeleteCommitsPriorPending() {
        Board first = drawnScratchpadPage(a, 10f);
        Board second = drawnScratchpadPage(a, 20f);
        a.repo.deletePage(first.id);
        assertNull(a.repo.placeOf(first.id));
        a.repo.deletePage(second.id);
        // First delete committed when second started — outbox has scratchpad log.
        assertNotNull(a.db.dao().outbox(OutboxEntry.LOG, NotebookPaper.sheetId(null)));
        assertNull(a.repo.placeOf(second.id));
        // Undo only restores the most recent (second); first stays gone.
        assertTrue(a.repo.undoPendingDelete());
        assertNull(a.repo.placeOf(first.id));
        assertNotNull(a.repo.placeOf(second.id));
    }

    private static Board drawnScratchpadPage(Device d, float y) {
        if (!d.repo.isSheetReady(null)) {
            d.ensureReady();
        }
        List<Board> pages = d.repo.scratchpadPages();
        Board page = pages.isEmpty() || !pages.get(pages.size() - 1).isBlank()
                ? d.repo.createPage(null)
                : pages.get(pages.size() - 1);
        TestInk.draw(page, y);
        d.tick();
        d.repo.saveInk(page);
        return page;
    }

    /** Push {@code from}'s outbox and pull it into {@code to}, including notebook logs. */
    private void relay(Device from, Device to) {
        SyncStore.PushBatch batch = from.repo.pendingPush(100);
        SyncStore.PullPage page = new SyncStore.PullPage();
        List<SyncStore.PushResult> results = new ArrayList<>();
        for (NotebookEntity n : batch.notebooks) {
            NotebookEntity copy = n.copy();
            copy.rev = ++rev;
            page.notebooks.add(copy);
            results.add(new SyncStore.PushResult(OutboxEntry.NOTEBOOK, n.id, SyncStore.PushResult.APPLIED, copy.rev));
        }
        for (NotebookLogEntity log : batch.logs) {
            NotebookLogEntity copy = log.copy();
            copy.rev = ++rev;
            page.logs.add(copy);
            results.add(new SyncStore.PushResult(OutboxEntry.LOG, log.id, SyncStore.PushResult.APPLIED, copy.rev));
        }
        page.blobs.putAll(batch.blobs);
        page.cursor = rev;
        try {
            to.repo.applyPull(page);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        from.repo.applyPushResults(batch, results);
    }

    private static List<String> inkedIds(List<Board> pages) {
        List<String> ids = new ArrayList<>();
        for (Board page : pages) {
            if (!page.isBlank()) {
                ids.add(page.id);
            }
        }
        return ids;
    }
}
