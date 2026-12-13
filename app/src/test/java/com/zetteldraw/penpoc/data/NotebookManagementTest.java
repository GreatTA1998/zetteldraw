package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.Notebook;
import com.zetteldraw.penpoc.data.db.BoardEntity;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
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

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class NotebookManagementTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private RoomBoardRepository repo;

    @Before
    public void setUp() throws Exception {
        device = new Device("a", tmp.newFolder("a"), 20_000_000L);
        repo = device.repo;
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void createAppendsAfterExistingNotebooks() {
        BoardRepository.NotebookInfo ideas = repo.createNotebook("  ideas   for later ");
        assertEquals("ideas for later", ideas.title());
        BoardRepository.NotebookInfo last = repo.createNotebook("zzz");
        List<BoardRepository.NotebookInfo> all = repo.notebooks();
        // 3 seeds + ideas + zzz
        assertEquals(5, all.size());
        assertEquals(ideas.id(), all.get(3).id());
        assertEquals(last.id(), all.get(4).id());
        NotebookEntity row = device.db.dao().notebook(ideas.id());
        assertTrue(row.position.compareTo(
                device.db.dao().notebook(Notebook.NOTEBOOK_3.uuid).position) > 0);
        assertEquals(0, row.rev);
        assertNotNull(device.db.dao().outbox(OutboxEntry.NOTEBOOK, ideas.id()));
        assertNull("blank titles are rejected", repo.createNotebook("   "));
    }

    /** UI seeds via ensureSheet + ensureFirstPage (Create (+) path). */
    @Test
    public void firstPageUsesCreatePagePath() {
        BoardRepository.NotebookInfo n = repo.createNotebook("fresh");
        assertTrue(repo.pages(n.id()).isEmpty());
        assertTrue(repo.ensureSheet(n.id(), 800));
        Board first = repo.ensureFirstPage(n.id());
        assertNotNull(first);
        assertTrue(first.isBlank());
        assertEquals(1, repo.pages(n.id()).size());
        assertSame(first, repo.ensureFirstPage(n.id()));
        assertTrue(repo.isSheetReady(n.id()));
    }

    @Test
    public void scratchpadEnsureFirstPageSeedsOneBlank() {
        assertTrue(repo.ensureSheet(null, 800));
        assertTrue(repo.pages(null).isEmpty());
        Board first = repo.ensureFirstPage(null);
        assertNotNull(first);
        assertTrue(first.isBlank());
        assertEquals(1, repo.pages(null).size());
        assertSame(first, repo.ensureFirstPage(null));
    }

    @Test
    public void renameBumpsUpdatedAtAndRequeues() {
        repo.queuePlaceholderSeedsForUpload();
        SyncStore.PushBatch batch = repo.pendingPush(50);
        List<SyncStore.PushResult> results = new ArrayList<>();
        for (NotebookEntity n : batch.notebooks) {
            results.add(new SyncStore.PushResult(OutboxEntry.NOTEBOOK, n.id, SyncStore.PushResult.APPLIED, 4));
        }
        repo.applyPushResults(batch, results);
        assertEquals(0, repo.outboxSize());

        long now = device.tick();
        repo.renameNotebook(Notebook.NOTEBOOK_1.uuid, "stand-up");
        NotebookEntity row = device.db.dao().notebook(Notebook.NOTEBOOK_1.uuid);
        assertEquals("stand-up", row.title);
        assertEquals(now, row.updatedAt);
        assertEquals("base rev stays the last synced rev", 4, row.rev);
        assertEquals(OutboxEntry.UPSERT, device.db.dao().outbox(OutboxEntry.NOTEBOOK, row.id).op);
        assertEquals("stand-up", repo.notebooks().get(0).title());
    }

    @Test
    public void deleteTombstonesAndReturnsPagesToScratchpadInOrder() {
        Board keep = inked(5f);
        Board a = inked(10f);
        Board b = inked(20f);
        repo.movePageToNotebook(a.id, Notebook.NOTEBOOK_2.uuid);
        repo.movePageToNotebook(b.id, Notebook.NOTEBOOK_2.uuid);

        device.tick();
        repo.deleteNotebook(Notebook.NOTEBOOK_2.uuid);

        NotebookEntity row = device.db.dao().notebook(Notebook.NOTEBOOK_2.uuid);
        assertNotNull(row.deletedAt);
        assertEquals(OutboxEntry.DELETE, device.db.dao().outbox(OutboxEntry.NOTEBOOK, row.id).op);
        // Notebook 1 + Notebook 3
        assertEquals(2, repo.notebooks().size());
        assertTrue(repo.notebookPages(Notebook.NOTEBOOK_2.uuid).isEmpty());

        List<Board> scratch = repo.scratchpadPages();
        assertEquals(RoomBoardRepositoryTest.ids(keep, a, b), RoomBoardRepositoryTest.ids(scratch).subList(0, 3));
        // no soft trailing blank
        assertEquals(1, TestInk.strokesOf(scratch.get(1)).size());

        device.reopen();
        assertEquals("seed is not re-created after delete", 2, device.repo.notebooks().size());
    }

    @Test
    public void moveIntoNewNotebookAndNotIntoDeletedOne() {
        Board a = inked(10f);
        BoardRepository.NotebookInfo fresh = repo.createNotebook("fresh");
        repo.movePageToNotebook(a.id, fresh.id());
        assertEquals(RoomBoardRepositoryTest.ids(a), RoomBoardRepositoryTest.ids(repo.notebookPages(fresh.id())));

        repo.deleteNotebook(fresh.id());
        Board b = inked(20f);
        repo.movePageToNotebook(b.id, fresh.id());
        assertTrue(repo.notebookPages(fresh.id()).isEmpty());
        assertTrue(RoomBoardRepositoryTest.ids(repo.scratchpadPages()).contains(b.id));
    }

    @Test
    public void seedsLoseToAnyRealEditFromAnotherDevice() throws Exception {
        NotebookEntity seed = device.db.dao().notebook(Notebook.NOTEBOOK_1.uuid);
        assertEquals(0, seed.updatedAt);
        NotebookEntity remote = seed.copy();
        remote.title = "renamed elsewhere";
        remote.updatedAt = 1;
        remote.rev = 3;
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.notebooks.add(remote);
        page.cursor = 3;
        repo.applyPull(page);
        assertEquals("renamed elsewhere", device.db.dao().notebook(seed.id).title);
    }

    @Test
    public void pulledDeleteSendsLocallyFiledPagesToScratchpad() throws Exception {
        // Ready SoT: pull-delete must Move inked slices like local deleteNotebook
        // (BoardEntity notebookId=null alone is not enough after Ready-only pages).
        // Empty Scratchpad dest is the hard case — filed pages must land as real
        // slices (no soft trailing blank projection).
        device.ensureReady();
        device.ensureReady(Notebook.NOTEBOOK_3.uuid);
        Board a = inked(10f);
        assertTrue(repo.movePageToNotebook(a.id, Notebook.NOTEBOOK_3.uuid));
        assertTrue(RoomBoardRepositoryTest.ids(repo.notebookPages(Notebook.NOTEBOOK_3.uuid)).contains(a.id));
        NotebookEntity remote = device.db.dao().notebook(Notebook.NOTEBOOK_3.uuid).copy();
        remote.deletedAt = device.tick();
        remote.updatedAt = remote.deletedAt;
        remote.rev = 8;
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.notebooks.add(remote);
        page.cursor = 8;
        repo.applyPull(page);
        // Notebook 1 + Notebook 2
        assertEquals(2, repo.notebooks().size());
        assertTrue(repo.notebookPages(Notebook.NOTEBOOK_3.uuid).isEmpty());
        assertFalse(repo.isSheetReady(Notebook.NOTEBOOK_3.uuid));
        List<Board> scratch = repo.scratchpadPages();
        assertTrue(RoomBoardRepositoryTest.ids(scratch).contains(a.id));
        Board landed = scratch.get(RoomBoardRepositoryTest.ids(scratch).indexOf(a.id));
        assertEquals(1, TestInk.strokesOf(landed).size());
    }

    @Test
    public void parentPagesExcludeTheChildsInk() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        assertEquals(shelf.id(), chapter.parentId());
        assertTrue(TestSheets.ready(repo, shelf.id(), 800));
        assertTrue(TestSheets.ready(repo, chapter.id(), 800));
        Board parentPage = repo.pages(shelf.id()).get(0);
        Board childPage = repo.pages(chapter.id()).get(0);
        assertNotEquals(parentPage.sheetId, childPage.sheetId);
        TestInk.appendCovering(parentPage.paper, TestInk.stroke(11f, 20f, 4));
        TestInk.appendCovering(childPage.paper, TestInk.stroke(99f, 20f, 4));
        repo.saveInk(parentPage);
        repo.saveInk(childPage);

        for (Board page : repo.pages(shelf.id())) {
            if (page.paper == null) {
                continue;
            }
            for (com.zetteldraw.penpoc.InkRenderer.InkStroke stroke : page.paper.strokes()) {
                assertTrue(stroke.points.get(0).x < 50f);
            }
        }
        assertEquals(99f, repo.pages(chapter.id()).get(0).paper.strokes().get(0).points.get(0).x, 0.01f);
        // No auto blank after ink — parent sheet has the one inked page.
        assertEquals(1, repo.pages(shelf.id()).size());
    }

    @Test
    public void placeReordersAmongSiblingsWithOneFractionalWrite() {
        BoardRepository.NotebookInfo alpha = repo.createNotebook("alpha");
        BoardRepository.NotebookInfo beta = repo.createNotebook("beta");
        BoardRepository.NotebookInfo gamma = repo.createNotebook("gamma");
        List<String> top = childIds(null);
        assertTrue(top.indexOf(alpha.id()) < top.indexOf(beta.id()));
        assertTrue(top.indexOf(beta.id()) < top.indexOf(gamma.id()));
        String alphaPos = device.db.dao().notebook(alpha.id()).position;
        String betaPos = device.db.dao().notebook(beta.id()).position;

        assertTrue(repo.placeNotebook(gamma.id(), null, alpha.id()));
        top = childIds(null);
        assertEquals(gamma.id(), top.get(top.indexOf(alpha.id()) - 1));
        NotebookEntity moved = device.db.dao().notebook(gamma.id());
        assertTrue(moved.position.compareTo(alphaPos) < 0);
        assertEquals(OutboxEntry.UPSERT, device.db.dao().outbox(OutboxEntry.NOTEBOOK, gamma.id()).op);
        assertEquals("siblings are never rewritten", alphaPos, device.db.dao().notebook(alpha.id()).position);
        assertEquals(betaPos, device.db.dao().notebook(beta.id()).position);

        assertTrue(repo.placeNotebook(gamma.id(), null, null));
        top = childIds(null);
        assertEquals(gamma.id(), top.get(top.size() - 1));
    }

    @Test
    public void placeNestsBeforeASiblingAndUnnestsBeforeATopLevel() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        BoardRepository.NotebookInfo notes = repo.createNotebook("notes", shelf.id());
        BoardRepository.NotebookInfo other = repo.createNotebook("other");

        assertTrue(repo.placeNotebook(notes.id(), shelf.id(), chapter.id()));
        assertEquals(List.of(notes.id(), chapter.id()), childIds(shelf.id()));

        // Nest a top-level notebook as the first child of shelf.
        assertTrue(repo.placeNotebook(other.id(), shelf.id(), notes.id()));
        assertEquals(List.of(other.id(), notes.id(), chapter.id()), childIds(shelf.id()));

        // Un-nest chapter to top level, right before shelf.
        assertTrue(repo.placeNotebook(chapter.id(), null, shelf.id()));
        assertEquals(List.of(other.id(), notes.id()), childIds(shelf.id()));
        List<String> top = childIds(null);
        assertEquals(chapter.id(), top.get(top.indexOf(shelf.id()) - 1));

        // Into shelf, last.
        assertTrue(repo.placeNotebook(chapter.id(), shelf.id(), null));
        assertEquals(List.of(other.id(), notes.id(), chapter.id()), childIds(shelf.id()));
    }

    @Test
    public void placeAlreadyInSlotWritesNothing() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        BoardRepository.NotebookInfo notes = repo.createNotebook("notes", shelf.id());
        NotebookEntity before = device.db.dao().notebook(chapter.id()).copy();
        device.tick();

        assertTrue(repo.placeNotebook(chapter.id(), shelf.id(), notes.id()));
        assertTrue(repo.placeNotebook(notes.id(), shelf.id(), null));
        assertTrue("already top-level is a no-op", repo.placeNotebook(shelf.id(), null, null));

        NotebookEntity after = device.db.dao().notebook(chapter.id());
        assertEquals(before.position, after.position);
        assertEquals(before.updatedAt, after.updatedAt);
        assertEquals(before.parentId, after.parentId);
    }

    /**
     * The no-lost-notebook invariant: a refused place is a pure read. Every
     * row (parent, position, updatedAt) and the live id set are byte-identical
     * after the whole list of bad drops.
     */
    @Test
    public void refusedPlacesLeaveEveryRowUntouched() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        BoardRepository.NotebookInfo scene = repo.createNotebook("scene", chapter.id());
        BoardRepository.NotebookInfo other = repo.createNotebook("other");
        BoardRepository.NotebookInfo gone = repo.createNotebook("gone");
        repo.deleteNotebook(gone.id());
        // Two siblings sharing one position key (a sync artefact): no key fits between them.
        BoardRepository.NotebookInfo twinA = repo.createNotebook("twinA", other.id());
        BoardRepository.NotebookInfo twinB = repo.createNotebook("twinB", other.id());
        NotebookEntity twin = device.db.dao().notebook(twinB.id());
        twin.position = device.db.dao().notebook(twinA.id()).position;
        device.db.dao().upsertNotebook(twin);
        String secondTwin = childIds(other.id()).get(1);
        String snapshot = treeSnapshot();
        device.tick();

        assertFalse("onto itself", repo.placeNotebook(shelf.id(), shelf.id(), null));
        assertFalse("into a child", repo.placeNotebook(shelf.id(), chapter.id(), null));
        assertFalse("into a grandchild", repo.placeNotebook(shelf.id(), scene.id(), null));
        assertFalse("before a child (parent would be itself)", repo.placeNotebook(shelf.id(), shelf.id(), chapter.id()));
        assertFalse("missing parent", repo.placeNotebook(chapter.id(), "not-a-notebook", null));
        assertFalse("into a deleted notebook", repo.placeNotebook(scene.id(), gone.id(), null));
        assertFalse("before a deleted sibling", repo.placeNotebook(scene.id(), null, gone.id()));
        assertFalse("sibling under another parent", repo.placeNotebook(chapter.id(), shelf.id(), other.id()));
        assertFalse("before itself", repo.placeNotebook(chapter.id(), shelf.id(), chapter.id()));
        assertFalse("missing sibling", repo.placeNotebook(chapter.id(), shelf.id(), "missing"));
        assertFalse("missing notebook", repo.placeNotebook("missing", null, null));
        assertFalse("no key between equal positions", repo.placeNotebook(scene.id(), other.id(), secondTwin));

        assertEquals(snapshot, treeSnapshot());
        // 3 seeds + shelf, chapter, scene, other, twinA, twinB
        assertEquals(9, repo.notebooks().size());
    }

    /**
     * Sync can leave a parent pointer dangling (parent never arrived, or
     * tombstoned elsewhere) or looping (two devices nested A under B and B
     * under A). The one tree rule shows such notebooks at top level, the menu
     * and placeNotebook agree on that tree, and any drop repairs the pointer.
     */
    @Test
    public void createAndPlaceIgnoreNonOrderKeyPositions() {
        NotebookEntity stressA = device.db.dao().notebook(repo.createNotebook("seed").id()).copy();
        stressA.id = "a1111111-1111-4111-8111-111111111111";
        stressA.title = "stress 32mb";
        stressA.position = "zzzz-stress-a";
        device.db.dao().upsertNotebook(stressA);
        NotebookEntity stressB = stressA.copy();
        stressB.id = "a3333333-3333-4333-8333-333333333333";
        stressB.title = "stress dest";
        stressB.position = "zzzz-stress-b";
        device.db.dao().upsertNotebook(stressB);

        BoardRepository.NotebookInfo created = repo.createNotebook("after junk");
        assertNotNull(created);
        assertTrue(Positions.isOrderKey(device.db.dao().notebook(created.id()).position));
        assertEquals("zzzz-stress-a", device.db.dao().notebook(stressA.id).position);
        assertEquals("zzzz-stress-b", device.db.dao().notebook(stressB.id).position);

        assertTrue(repo.placeNotebook(created.id(), null, stressB.id));
        assertTrue(Positions.isOrderKey(device.db.dao().notebook(created.id()).position));
        assertEquals("zzzz-stress-a", device.db.dao().notebook(stressA.id).position);
        assertEquals("zzzz-stress-b", device.db.dao().notebook(stressB.id).position);
        assertEquals("stress dest", device.db.dao().notebook(stressB.id).title);
    }

    @Test
    public void danglingAndLoopingParentsShowAtTopLevelAndAnyDropRepairsThem() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo ringA = repo.createNotebook("ringA");
        BoardRepository.NotebookInfo ringB = repo.createNotebook("ringB", ringA.id());
        BoardRepository.NotebookInfo under = repo.createNotebook("under", ringB.id());
        NotebookEntity orphan = device.db.dao().notebook(shelf.id()).copy();
        orphan.id = "orphan";
        orphan.parentId = "never-arrived";
        orphan.position = Positions.after(device.db.dao().lastNotebookPosition());
        device.db.dao().upsertNotebook(orphan);
        NotebookEntity a = device.db.dao().notebook(ringA.id());
        a.parentId = ringB.id();
        device.db.dao().upsertNotebook(a);

        assertNull("dangling pointer reads as top level", parentOf("orphan"));
        assertNull("each member of the loop reads as top level", parentOf(ringA.id()));
        assertNull(parentOf(ringB.id()));
        assertEquals("a notebook below the loop stays where its pointer says", ringB.id(), parentOf(under.id()));
        assertEquals("every live notebook listed once", 8, repo.notebooks().size());

        assertTrue("before a dangling notebook, as shown", repo.placeNotebook(shelf.id(), null, "orphan"));
        List<String> top = childIds(null);
        assertEquals(shelf.id(), top.get(top.indexOf("orphan") - 1));
        assertTrue("into a looping notebook, as shown", repo.placeNotebook(shelf.id(), ringA.id(), null));
        assertEquals(List.of(shelf.id()), childIds(ringA.id()));
        assertFalse("but never under its own subtree", repo.placeNotebook(ringB.id(), under.id(), null));

        assertTrue("the slot already shown writes nothing", repo.placeNotebook("orphan", null, null));
        assertEquals("so a parent that arrives later still counts", "never-arrived", device.db.dao().notebook("orphan").parentId);
        assertTrue("a loop member into its loop-mate, as shown", repo.placeNotebook(ringB.id(), ringA.id(), null));
        assertEquals("the mate's ignored pointer is cut", null, device.db.dao().notebook(ringA.id()).parentId);
        assertEquals(List.of(shelf.id(), ringB.id()), childIds(ringA.id()));
        assertNull(parentOf(ringA.id()));
        assertEquals(ringB.id(), parentOf(under.id()));
        assertEquals(8, repo.notebooks().size());
    }

    private String parentOf(String id) {
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (each.id().equals(id)) {
                return each.parentId();
            }
        }
        throw new AssertionError("not listed: " + id);
    }

    private List<String> childIds(String parentId) {
        ArrayList<String> ids = new ArrayList<>();
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (java.util.Objects.equals(each.parentId(), parentId)) {
                ids.add(each.id());
            }
        }
        return ids;
    }

    /** Every live row's identity, parent, position and updatedAt, in list order. */
    private String treeSnapshot() {
        StringBuilder out = new StringBuilder();
        for (NotebookEntity row : device.db.dao().liveNotebooks()) {
            out.append('|').append(row.id).append(':').append(row.parentId).append(':')
                    .append(row.position).append(':').append(row.updatedAt);
        }
        return out.toString();
    }

    @Test
    public void archiveKeepsParentPointerAndQueuesUpsert() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        String parentBefore = device.db.dao().notebook(chapter.id()).parentId;

        repo.setNotebookArchived(chapter.id(), true);

        NotebookEntity row = device.db.dao().notebook(chapter.id());
        assertTrue(row.archived);
        assertEquals(parentBefore, row.parentId);
        assertNotNull(device.db.dao().outbox(OutboxEntry.NOTEBOOK, chapter.id()));
        assertEquals(shelf.id(), repo.notebooks().stream()
                .filter(n -> n.id().equals(chapter.id())).findFirst().orElseThrow().parentId());

        repo.setNotebookArchived(chapter.id(), false);
        assertFalse(device.db.dao().notebook(chapter.id()).archived);
    }

    @Test
    public void deletePromotesChildrenAndKeepsTheirPages() {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        Board childPage = inked(30f);
        repo.movePageToNotebook(childPage.id, chapter.id());
        Board parentPage = inked(40f);
        repo.movePageToNotebook(parentPage.id, shelf.id());
        String childPos = device.db.dao().notebook(chapter.id()).position;

        repo.deleteNotebook(shelf.id());

        NotebookEntity child = device.db.dao().notebook(chapter.id());
        assertNull(child.deletedAt);
        assertNull(child.parentId);
        assertEquals(childPos, child.position);
        assertTrue(RoomBoardRepositoryTest.ids(repo.notebookPages(chapter.id())).contains(childPage.id));
        assertTrue(RoomBoardRepositoryTest.ids(repo.scratchpadPages()).contains(parentPage.id));
        assertNotNull(device.db.dao().outbox(OutboxEntry.NOTEBOOK, chapter.id()));
    }

    @Test
    public void pulledTombstonePromotesLocalChildren() throws Exception {
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        NotebookEntity remote = device.db.dao().notebook(shelf.id()).copy();
        remote.deletedAt = device.tick();
        remote.updatedAt = remote.deletedAt;
        remote.rev = 8;
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.notebooks.add(remote);
        page.cursor = 8;
        repo.applyPull(page);
        assertNull(device.db.dao().notebook(chapter.id()).parentId);
        assertNotNull(device.db.dao().outbox(OutboxEntry.NOTEBOOK, chapter.id()));
        assertEquals(OutboxEntry.UPSERT, device.db.dao().outbox(OutboxEntry.NOTEBOOK, chapter.id()).op);
    }

    private Board inked(float x) {
        if (!repo.isSheetReady(null)) {
            device.ensureReady();
        }
        if (!repo.isSheetReady(Notebook.NOTEBOOK_2.uuid)) {
            device.ensureReady(Notebook.NOTEBOOK_2.uuid);
        }
        List<Board> pages = repo.scratchpadPages();
        Board page = pages.isEmpty() || !pages.get(pages.size() - 1).isBlank()
                ? repo.createPage(null)
                : pages.get(pages.size() - 1);
        TestInk.draw(page, x);
        device.tick();
        repo.saveInk(page);
        return page;
    }
}
