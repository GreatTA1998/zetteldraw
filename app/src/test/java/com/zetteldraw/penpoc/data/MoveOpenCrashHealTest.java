package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.CrashStateReport;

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
        CrashStateReport.clear(device.root);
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
        writeLog(drawer, zdlWithSlice(PAGE, pageId, ABSURD_HEIGHT));

        repo.invalidateOpenSheet(drawer);
        assertTrue("open must Ready after heal", repo.ensureSheet(drawer, PAGE));
        List<Board> pages = repo.pages(drawer);
        assertFalse(pages.isEmpty());
        assertEquals("recoverable page kept", pageId, pages.get(0).id);
        // Clamp to notebook sliceHeight (PAGE), not MAX_SLICE_HEIGHT — 32k still OOMs paint.
        assertEquals(PAGE, pages.get(0).slicePx);
        assertNotNull(CrashStateReport.read(device.root));
        assertTrue(CrashStateReport.read(device.root).contains(pageId)
                || CrashStateReport.read(device.root).contains("height"));
    }

    @Test
    public void readLogThrowableQuarantinesAndOpensEmptyReady() throws Exception {
        // v237 dead end: OOM/Error on read before heal recorded → ensure false →
        // "Could not open sheet — tap a notebook" with no pages. Must quarantine
        // bytes, install empty Ready, and write crash-state.
        String pageId = UUID.randomUUID().toString();
        writeLog(drawer, zdlWithSlice(PAGE, pageId, PAGE));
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

        assertTrue(repo.ensureSheet(drawer, PAGE));
        assertTrue(repo.isSheetReady(drawer));
        assertTrue("empty Ready after read Throwable", repo.pages(drawer).isEmpty());
        String report = CrashStateReport.read(device.root);
        assertNotNull(report);
        assertTrue(report.contains("open-Throwable") || report.contains("quarantine"));
        File[] corrupt = device.inkDir().listFiles((dir, name) -> name.contains(".zdl.corrupt"));
        assertTrue(corrupt != null && corrupt.length >= 1);
    }

    @Test
    public void forceEmptyReadyOpensCreateOnlyWithoutWipingOtherNotebooks() throws Exception {
        Board stay = createInked(null, "scratch");
        writeLog(drawer, zdlWithSlice(PAGE, UUID.randomUUID().toString(), ABSURD_HEIGHT));
        repo.invalidateOpenSheet(drawer);
        assertTrue(repo.forceEmptyReady(drawer, NotebookPaper.PAGE_WIDTH, PAGE, "test force"));
        assertTrue(repo.isSheetReady(drawer));
        assertTrue(repo.pages(drawer).isEmpty());
        assertTrue(repo.ensureSheet(null, PAGE));
        assertTrue("Scratchpad untouched",
                repo.pages(null).stream().anyMatch(b -> stay.id.equals(b.id)));
        assertNotNull(CrashStateReport.read(device.root));
    }

    @Test
    public void duplicateSliceIdsOnDestHealsAndOpens() throws Exception {
        String id = UUID.randomUUID().toString();
        byte[] once = zdlWithSlice(PAGE, id, PAGE);
        // Two identical headers concatenated is not valid; craft one header with
        // two slices sharing an id (corrupt Move / double-append shape).
        writeLog(drawer, zdlWithDuplicateIds(PAGE, id));

        repo.invalidateOpenSheet(drawer);
        assertTrue(repo.ensureSheet(drawer, PAGE));
        List<Board> pages = repo.pages(drawer);
        assertEquals(1, pages.size());
        assertEquals(id, pages.get(0).id);
        assertNotNull(CrashStateReport.read(device.root));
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
            assertTrue(page.slicePx > 0 && page.slicePx <= NotebookPaper.MAX_SLICE_HEIGHT);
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
        assertNotNull(CrashStateReport.read(device.root));
    }

    private Board createInked(String notebookId, String strokeId) {
        Board blank = repo.createPage(notebookId);
        TestInk.appendCovering(blank.paper, TestInk.stroke(12f, blank.paperOrigin + 40f, 6), blank.id);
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

    /** One-slice ZDL v2 with a chosen height (may be absurd). */
    private static byte[] zdlWithSlice(int sliceHeight, String id, int height) {
        byte[] idBytes = id.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(64 + idBytes.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) 'Z').put((byte) 'D').put((byte) 'L').put((byte) 2);
        buf.putInt(NotebookPaper.PAGE_WIDTH);
        buf.putInt(sliceHeight);
        buf.putInt(1);
        buf.putInt(height);
        buf.putShort((short) idBytes.length);
        buf.put(idBytes);
        return java.util.Arrays.copyOf(buf.array(), buf.position());
    }

    private static byte[] zdlWithDuplicateIds(int sliceHeight, String id) {
        byte[] idBytes = id.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(128 + 2 * idBytes.length).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) 'Z').put((byte) 'D').put((byte) 'L').put((byte) 2);
        buf.putInt(NotebookPaper.PAGE_WIDTH);
        buf.putInt(sliceHeight);
        buf.putInt(2);
        buf.putInt(sliceHeight);
        buf.putShort((short) idBytes.length);
        buf.put(idBytes);
        buf.putInt(sliceHeight);
        buf.putShort((short) idBytes.length);
        buf.put(idBytes);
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
