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

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Wipe shares delete's one undo slot: memory tear, disk stays pre-wipe until
 * commit, Undo restores the snapshot bit for bit. A wipe does not tombstone
 * links. Sync of the wipe waits until the window ends.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PageWipeUndoTest {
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
    public void undoRestoresEveryStrokeAndThePreWipeLog() throws Exception {
        Board first = drawn(a, 10f);
        Board second = drawn(a, 20f);
        // Cross the dashed mark so wipe cuts the stroke and Undo must put both pieces back.
        TestInk.appendCovering(first.paper(), TestInk.stroke(8f, first.paperOrigin() + first.slicePx() - 20f, 24));
        a.repo.saveInk(first);
        NotebookPaper paper = first.paper();
        byte[] logBefore = TestInk.logOf(a, first);
        Set<String> strokeIdsBefore = paper.strokeIdSet();
        List<com.zetteldraw.penpoc.InkRenderer.InkStroke> inkBefore =
                new ArrayList<>(paper.touching(paper.indexOfSliceId(first.id)));
        int outboxBefore = a.repo.outboxSize();

        assertTrue(a.repo.wipePage(first.id));
        assertTrue(first.isBlank());
        assertEquals(first.id, a.repo.scratchpadPages().get(0).id);
        assertEquals("deferred wipe must not sync yet", outboxBefore, a.repo.outboxSize());
        assertArrayEquals("disk stays pre-wipe during the undo window", logBefore,
                Files.readAllBytes(a.inkDir().toPath().resolve(NotebookPaper.sheetId(null) + ".zdl")));

        assertTrue(a.repo.undoPendingDelete());
        TestInk.assertLog(logBefore, paper);
        assertArrayEquals(logBefore, Files.readAllBytes(
                a.inkDir().toPath().resolve(NotebookPaper.sheetId(null) + ".zdl")));
        assertEquals(strokeIdsBefore, paper.strokeIdSet());
        TestInk.assertSameInk(inkBefore, paper.touching(paper.indexOfSliceId(first.id)));
        assertEquals(second.id, a.repo.scratchpadPages().get(1).id);
        assertFalse(a.repo.undoPendingDelete());
    }

    @Test
    public void commitSyncsTheWipeAndKeepsThePage() {
        Board first = drawn(a, 10f);
        Board second = drawn(a, 20f);
        relay(a, b);
        b.ensureReady();
        String firstId = first.id;

        a.tick();
        assertTrue(a.repo.wipePage(firstId));
        assertNull(a.db.dao().outbox(OutboxEntry.LOG, NotebookPaper.sheetId(null)));
        a.repo.commitPendingDelete();
        assertNotNull(a.db.dao().outbox(OutboxEntry.LOG, NotebookPaper.sheetId(null)));

        relay(a, b);
        b.ensureReady();
        List<Board> remote = b.repo.scratchpadPages();
        assertEquals(2, remote.size());
        assertEquals(firstId, remote.get(0).id);
        assertTrue(remote.get(0).isBlank());
        assertEquals(second.id, remote.get(1).id);
        assertFalse(remote.get(1).isBlank());
    }

    @Test
    public void pullDuringTheUndoWindowCannotReplaceTheHeldSheet() throws Exception {
        Board first = drawn(a, 10f);
        drawn(a, 20f);
        relay(a, b);
        byte[] logBefore = TestInk.logOf(a, first);
        Set<String> idsBefore = first.paper().strokeIdSet();

        assertTrue(a.repo.wipePage(first.id));
        // Remote still has the pre-wipe log. Live holdFlush must refuse to adopt it
        // or a later Undo, and must not write the held wipe either.
        relay(b, a);
        a.ensureReady();
        assertTrue(a.repo.scratchpadPages().get(0).isBlank());
        assertTrue(a.repo.undoPendingDelete());
        TestInk.assertLog(logBefore, first.paper());
        assertEquals(idsBefore, first.paper().strokeIdSet());
        assertFalse(a.repo.scratchpadPages().get(0).isBlank());
    }

    @Test
    public void committedWipeKeepsLinks() {
        BoardRepository.NotebookInfo notebook = a.repo.createNotebook("links");
        a.ensureReady(notebook.id());
        Board source = a.repo.createPage(notebook.id());
        TestInk.draw(source, 10f);
        a.repo.saveInk(source);
        Board target = a.repo.createPage(notebook.id());
        TestInk.draw(target, 20f);
        a.repo.saveInk(target);
        assertNotNull(a.repo.createLink(source.id, target.id));

        assertTrue(a.repo.wipePage(source.id));
        assertEquals(1, a.repo.linksTouching(source.id).size());
        a.repo.commitPendingDelete();
        assertEquals("the page is still there", 1, a.repo.linksTouching(source.id).size());
        assertEquals(source.id, a.repo.notebookPages(notebook.id()).get(0).id);
        assertTrue(source.isBlank());
    }

    @Test
    public void deleteCommitsAPendingWipeAndUndoRestoresOnlyTheDelete() {
        Board first = drawn(a, 10f);
        Board second = drawn(a, 20f);
        assertTrue(a.repo.wipePage(first.id));
        assertTrue(a.repo.deletePage(second.id));
        assertTrue(a.repo.undoPendingDelete());
        assertTrue("wipe already committed", first.isBlank());
        assertNotNull(a.repo.placeOf(second.id));
        assertFalse(second.isBlank());
    }

    @Test
    public void createPageCommitsAPendingWipe() {
        Board page = drawn(a, 10f);
        assertTrue(a.repo.wipePage(page.id));
        assertNotNull(a.repo.createPage(null));
        assertFalse(a.repo.undoPendingDelete());
        a.repo.invalidateOpenSheet(null);
        a.ensureReady();
        assertTrue(a.repo.scratchpadPages().get(0).isBlank());
    }

    private static Board drawn(Device d, float y) {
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
}
