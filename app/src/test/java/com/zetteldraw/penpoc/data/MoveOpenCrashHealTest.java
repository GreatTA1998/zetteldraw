package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;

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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Elton (Boox tip v231): Move into a notebook then that notebook alone crash-opens.
 * Harness builds each suspected corrupt shape and runs the real ensure/open
 * projection path — must Ready without throwing and keep slice heights paint-safe.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class MoveOpenCrashHealTest {
    private static final int PAGE = 800;
    /** Bitmap/layout killers — valid ZDL header, fatal on paint if left alone. */
    private static final int ABSURD_HEIGHT = 50_000_000;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private RoomBoardRepository repo;
    private String drawer;

    @Before
    public void setUp() throws Exception {
        device = new Device("move-crash", tmp.newFolder("device"), 5_000_000L);
        repo = device.repo;
        drawer = repo.createNotebook("Zettel drawer").id();
        assertTrue(repo.ensureSheet(null, PAGE));
        assertTrue(repo.ensureSheet(drawer, PAGE));
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void absurdSliceHeightOnDestHealsAndOpensWithoutCrash() throws Exception {
        // Top hypothesis: post-move dest .zdl replays but a slice height is absurd
        // enough that layout/Bitmap alloc dies — every open of that notebook crashes.
        String pageId = UUID.randomUUID().toString();
        writeLog(drawer, zdl(PAGE, new String[]{pageId}, new int[]{ABSURD_HEIGHT}));

        repo.invalidateOpenSheet(drawer);
        assertTrue("open must Ready after heal", repo.ensureSheet(drawer, PAGE));
        List<Board> pages = repo.pages(drawer);
        assertFalse(pages.isEmpty());
        assertEquals("recoverable page kept", pageId, pages.get(0).id);
        // Clamp to notebook sliceHeight (PAGE), not MAX_SLICE_HEIGHT — 32k still OOMs paint.
        assertEquals(PAGE, pages.get(0).slicePx());
        assertTrue("open says it repaired", pages.get(0).paper().healedOnOpen);
        assertEquals("preimage kept", 1, parkedCount());
    }

    @Test
    public void readLogOutOfMemoryLeavesInkUntouched() throws Exception {
        // v238 quarantined on OOM: once the heap ran out, every healthy notebook
        // opened next was swapped for an empty log. OOM says nothing about bytes.
        String pageId = UUID.randomUUID().toString();
        writeLog(drawer, zdl(PAGE, new String[]{pageId}, new int[]{PAGE}));
        byte[] before = readLog(drawer);
        repo.invalidateOpenSheet(drawer);

        ThrowingReadInkStore boom = new ThrowingReadInkStore(device.inkDir());
        device.db.close();
        device.db = androidx.room.Room.databaseBuilder(
                        androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                        com.zetteldraw.penpoc.data.db.ZettelDatabase.class,
                        new File(device.root, "zetteldraw.db").getPath())
                .allowMainThreadQueries()
                .build();
        repo = new RoomBoardRepository(device.db, boom, new DirectoryMirror(device.mirrorDir()),
                Runnable::run, Runnable::run, device.clock::get);

        assertFalse(repo.ensureSheet(drawer, PAGE));
        assertTrue(repo.openFailure() instanceof OutOfMemoryError);
        assertTrue(java.util.Arrays.equals(before, readLog(drawer)));
        assertEquals(0, device.inkDir().list((dir, name) -> name.contains(".zdl.corrupt")).length);
    }

    @Test
    public void linkToDeletedPageDoesNotReplayTheLibrary() {
        // v239 "Zetteldraw": its page linked to a deleted page, and labelling the
        // link replayed every notebook into the heap until the process died.
        String other = repo.createNotebook("Other").id();
        assertTrue(repo.ensureSheet(other, PAGE));
        Board kept = createInked(other, "other");
        repo.invalidateOpenSheet(other);
        long replays = RoomBoardRepository.logReplays.get();

        assertNull(repo.placeOf(UUID.randomUUID().toString()));
        assertFalse("closed notebook stays closed", repo.isSheetReady(other));
        assertEquals(replays, RoomBoardRepository.logReplays.get());

        BoardRepository.PagePlace place = repo.placeOf(kept.id);
        assertEquals(other, place.notebookId());
        assertEquals(0, place.index());
    }

    @Test
    public void emptyLogWithQuarantinedInkIsRestored() throws Exception {
        // What v238 left on Elton's device: live log empty, real ink parked beside it.
        Board inked = createInked(drawer, "parked");
        byte[] ink = readLog(drawer);
        repo.invalidateOpenSheet(drawer);
        File live = new File(device.inkDir(), NotebookPaper.sheetId(drawer) + ".zdl");
        File parked = new File(device.inkDir(), live.getName() + ".corrupt." + System.currentTimeMillis());
        assertTrue(live.renameTo(parked));
        writeLog(drawer, NotebookPaper.empty(NotebookPaper.PAGE_WIDTH, PAGE).logBytes());

        assertTrue(repo.ensureSheet(drawer, PAGE));
        assertTrue(repo.pages(drawer).stream().anyMatch(b -> inked.id.equals(b.id)));
        assertTrue(java.util.Arrays.equals(ink, readLog(drawer)));
        assertTrue("parked copy kept", parked.isFile());
    }

    @Test
    public void duplicateSliceIdsOnDestHealsAndOpens() throws Exception {
        String id = UUID.randomUUID().toString();
        // One header with two slices sharing an id (corrupt Move / double-append shape).
        writeLog(drawer, zdl(PAGE, new String[]{id, id}, new int[]{PAGE, PAGE}));

        repo.invalidateOpenSheet(drawer);
        assertTrue(repo.ensureSheet(drawer, PAGE));
        List<Board> pages = repo.pages(drawer);
        assertEquals(1, pages.size());
        assertEquals(id, pages.get(0).id);
        assertTrue("open says it repaired", pages.get(0).paper().healedOnOpen);
        assertEquals("preimage kept", 1, parkedCount());
    }

    @Test
    public void sliceHealKeepsEveryPagesInkOnItsPage() throws Exception {
        // Absurd first page, a duplicate of it, then a healthy page: each stroke must
        // still sit on its own page after the heal, the duplicate's on the kept copy.
        int absurd = 40_000;
        NotebookPaper paper = NotebookPaper.replay(zdl(PAGE, new String[]{"a", "a", "b", "c"},
                new int[]{absurd, PAGE, PAGE, PAGE}));
        paper.appendStroke(TestInk.stroke(10f, 40f, 4));
        paper.appendStroke(TestInk.stroke(10f, absurd + 60f, 4));
        paper.appendStroke(TestInk.stroke(10f, absurd + PAGE + 80f, 4));
        paper.appendStroke(TestInk.stroke(10f, absurd + 2 * PAGE + 100f, 4));

        assertEquals(2, paper.healDamagedSlices().size());

        assertEquals(3, paper.sliceCount());
        assertEquals(PAGE, paper.heightAt(0));
        float[] firstY = new float[4];
        for (int i = 0; i < 4; i++) {
            firstY[i] = paper.strokes().get(i).points.get(0).y;
        }
        assertEquals(40f, firstY[0], 0f);
        assertEquals("duplicate's ink lands on the kept page", 60f, firstY[1], 0f);
        assertEquals(PAGE + 80f, firstY[2], 0f);
        assertEquals(2 * PAGE + 100f, firstY[3], 0f);
        assertEquals("heal is in the log", 3, NotebookPaper.replay(paper.bytes()).sliceCount());
    }

    @Test
    public void clampAloneKeepsLaterPagesInkOnTheirPages() throws Exception {
        NotebookPaper paper = NotebookPaper.replay(zdl(PAGE, new String[]{"a", "b"}, new int[]{40_000, PAGE}));
        paper.appendStroke(TestInk.stroke(10f, 40_080f, 4));

        assertEquals(1, paper.healDamagedSlices().size());

        assertEquals(1, paper.sliceIndexAt(paper.strokes().get(0).points.get(0).y));
        assertEquals(PAGE + 80f, paper.strokes().get(0).points.get(0).y, 0f);
    }

    @Test
    public void killAfterDestRewriteBeforeSourceFlushStillOpensBoth() {
        Board moved = createInked(null, "ink");
        String pageId = moved.id;
        assertTrue(repo.movePageToNotebook(pageId, drawer));
        // Simulate kill after dest-first rewrite: source still has pre-tear bytes
        // on a fresh reopen if we restore source disk — here memory already tore;
        // reopen from dest disk alone must open.
        byte[] destBytes = readLog(drawer);
        assertNotNull(destBytes);
        device.reopen();
        repo = device.repo;
        assertTrue(repo.ensureSheet(drawer, PAGE));
        List<Board> pages = repo.pages(drawer);
        assertTrue(pages.stream().anyMatch(b -> pageId.equals(b.id)));
        for (Board page : pages) {
            assertTrue(page.slicePx() > 0 && page.slicePx() <= NotebookPaper.MAX_SLICE_HEIGHT);
        }
    }

    @Test
    public void midMoveDestCommitGarbageRestoresAndDestStillOpens() throws Exception {
        Board seed = createInked(drawer, "stay");
        Board moving = createInked(null, "move");
        String movingId = moving.id;

        FailingCommitInkStore failing = new FailingCommitInkStore(device.inkDir());
        device.db.close();
        device.db = androidx.room.Room.databaseBuilder(
                        androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                        com.zetteldraw.penpoc.data.db.ZettelDatabase.class,
                        new File(device.root, "zetteldraw.db").getPath())
                .allowMainThreadQueries()
                .build();
        repo = new RoomBoardRepository(device.db, failing, new DirectoryMirror(device.mirrorDir()),
                Runnable::run, Runnable::run, device.clock::get);
        assertTrue(repo.ensureSheet(null, PAGE));
        assertTrue(repo.ensureSheet(drawer, PAGE));
        // Re-seat cache onto the pages we care about.
        assertNotNull(findPage(null, movingId));
        assertNotNull(findPage(drawer, seed.id));

        failing.corruptNextCommitFor = NotebookPaper.sheetId(drawer);
        boolean ok = repo.movePageToNotebook(movingId, drawer);
        assertFalse("move must refuse when dest verify fails", ok);

        repo.invalidateOpenSheet(drawer);
        assertTrue(repo.ensureSheet(drawer, PAGE));
        List<Board> dest = repo.pages(drawer);
        assertTrue("seed page preserved on dest",
                dest.stream().anyMatch(b -> seed.id.equals(b.id)));
        assertTrue("moved page must not land on a garbage dest",
                dest.stream().noneMatch(b -> movingId.equals(b.id)));
        assertTrue(repo.ensureSheet(null, PAGE));
        assertTrue("source still has the page",
                repo.pages(null).stream().anyMatch(b -> movingId.equals(b.id)));
    }

    @Test
    public void headerFatalDestQuarantinesAndOpensEmptyReady() throws Exception {
        writeLog(drawer, new byte[]{'X', 'X', 'X', 1, 2, 3, 4});
        repo.invalidateOpenSheet(drawer);
        assertTrue(repo.ensureSheet(drawer, PAGE));
        assertTrue(repo.isSheetReady(drawer));
        File[] corrupt = device.inkDir().listFiles((dir, name) -> name.contains(".zdl.corrupt"));
        assertTrue(corrupt != null && corrupt.length >= 1);
    }

    private int parkedCount() {
        return device.inkDir().list((dir, name) -> name.contains(".zdl.corrupt")).length;
    }

    private Board createInked(String notebookId, String strokeId) {
        Board blank = repo.createPage(notebookId);
        TestInk.appendCovering(blank.paper(), TestInk.stroke(12f, blank.paperOrigin() + 40f, 6), blank.id);
        // Rename stroke for assert helpers when needed.
        repo.saveInk(blank);
        return blank;
    }

    private Board findPage(String notebookId, String id) {
        for (Board b : repo.pages(notebookId)) {
            if (id.equals(b.id)) {
                return b;
            }
        }
        return null;
    }

    private void writeLog(String notebookId, byte[] bytes) throws Exception {
        File file = new File(device.inkDir(), NotebookPaper.sheetId(notebookId) + ".zdl");
        //noinspection ResultOfMethodCallIgnored
        device.inkDir().mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    private byte[] readLog(String notebookId) {
        try {
            return new InkFileStore(device.inkDir()).readLog(NotebookPaper.sheetId(notebookId));
        } catch (Exception e) {
            return null;
        }
    }

    /** ZDL v2 header with the given slices (heights may be absurd, ids may repeat). */
    private static byte[] zdl(int sliceHeight, String[] ids, int[] heights) {
        ByteBuffer buf = ByteBuffer.allocate(64 + 128 * ids.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) 'Z').put((byte) 'D').put((byte) 'L').put((byte) 2);
        buf.putInt(NotebookPaper.PAGE_WIDTH);
        buf.putInt(sliceHeight);
        buf.putInt(ids.length);
        for (int i = 0; i < ids.length; i++) {
            byte[] idBytes = ids[i].getBytes(StandardCharsets.UTF_8);
            buf.putInt(heights[i]);
            buf.putShort((short) idBytes.length);
            buf.put(idBytes);
        }
        return java.util.Arrays.copyOf(buf.array(), buf.position());
    }

    /** Corrupts dest rewrite commits so Move verify must refuse. */
    private static final class FailingCommitInkStore extends InkFileStore {
        volatile String corruptNextCommitFor;

        FailingCommitInkStore(File dir) {
            super(dir);
        }

        @Override
        public void commitTo(File staged, File target) throws java.io.IOException {
            String want = corruptNextCommitFor;
            if (want != null && target.getName().startsWith(want)) {
                corruptNextCommitFor = null;
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(new byte[]{'N', 'O', 'P', 'E'});
                }
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
                return;
            }
            super.commitTo(staged, target);
        }
    }

    /** Simulates OOM/Error while reading the live {@code .zdl}. */
    private static final class ThrowingReadInkStore extends InkFileStore {
        ThrowingReadInkStore(File dir) {
            super(dir);
        }

        @Override
        public byte[] readLog(String sheetId) {
            throw new OutOfMemoryError("simulated read OOM for " + sheetId);
        }
    }
}
