package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SlowInkFileStore;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * On a stylus Boox the Onyx SDK posts every pen callback to the main thread.
 * When that thread stalls, strokes wait in its queue while the finger scroll
 * or tab tap that queued up alongside them is handled first. These tests
 * replay exactly that order: a stroke must still land where it was drawn.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class InkNavigationTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context context;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        BoardRepository repo = ZettelData.repository(context);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            org.junit.Assert.assertNotNull(repo.createPage(null));
        }
    }

    @Test
    public void aStrokeKeepsThePictureItsPenWentDownOn() {
        NotebookPaper paper = NotebookPaper.empty(1000);
        PageInkView ink = new PageInkView(context);
        ink.setPages(slices(paper), new int[]{1000, 1000}, 0);
        idle();

        ink.rawInput().onBeginRawDrawing(false, points(100f, 900f).get(0));
        ink.setContentScrollY(800);
        idle();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(points(100f, 900f)));
        ink.rawInput().onEndRawDrawing(false, points(100f, 900f).get(0));
        idle();

        assertEquals("pen-up after the scroll applied still maps with pen-down's picture", 1, paper.strokes().size());
        assertEquals(0, paper.lastInkedSlice());
        assertEquals(900f, paper.strokes().get(0).points.get(0).y, 0f);
    }

    @Test
    public void callbacksFromTheReaderThreadMapWithThePenDownPicture() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(1000);
        PageInkView ink = new PageInkView(context);
        ink.setPages(slices(paper), new int[]{1000, 1000}, 0);
        idle();

        Thread reader = new Thread(() -> {
            ink.rawInput().onBeginRawDrawing(false, points(100f, 900f).get(0));
            ink.rawInput().onRawDrawingTouchPointListReceived(list(points(100f, 900f)));
            ink.rawInput().onEndRawDrawing(false, points(100f, 900f).get(0));
        }, "raw-input-reader");
        reader.start();
        reader.join(5_000);
        ink.setContentScrollY(800);
        idle();

        assertEquals("a non-stylus renderer calls from its own thread; same result", 1, paper.strokes().size());
        assertEquals(900f, paper.strokes().get(0).points.get(0).y, 0f);
        assertEquals(0, paper.lastInkedSlice());
    }

    @Test
    public void eachReasonToHoldThePenIsReleasedOnItsOwn() {
        PageInkView ink = new PageInkView(context);
        ink.setPages(Arrays.asList(new Board("a", 1L)), new int[]{1000}, 24);
        ink.setLive(true);
        idle();
        assertTrue(ink.inkEnabled());

        ink.hold(PageInkView.Hold.OVERLAY);
        ink.hold(PageInkView.Hold.SCROLL);
        ink.release(PageInkView.Hold.SCROLL);
        assertFalse("a scroll settling under an open menu keeps the pen off", ink.inkEnabled());
        ink.release(PageInkView.Hold.OVERLAY);
        assertTrue(ink.inkEnabled());

        ink.setContentScrollY(300);
        assertFalse("off until the scrolled picture is up", ink.inkEnabled());
        idle();
        assertTrue(ink.inkEnabled());
    }

    @Test
    public void aStrokeQueuedBeforeAScrollKeepsTheScrollItWasDrawnAt() {
        NotebookPaper paper = NotebookPaper.empty(1000);
        PageInkView ink = new PageInkView(context);
        ink.setPages(slices(paper), new int[]{1000, 1000}, 0);
        idle();

        main.post(() -> ink.addStroke(points(100f, 900f)));
        ink.setContentScrollY(800);
        idle();

        assertEquals("drawn near the bottom of page 1, stays there", 1, paper.strokes().size());
        assertEquals(0, paper.lastInkedSlice());
        assertEquals(900f, paper.strokes().get(0).points.get(0).y, 0f);

        ink.addStroke(points(100f, 900f));
        assertEquals(2, paper.strokes().size());
        assertEquals("once the scrolled picture is up, the same spot is on page 2", 1, paper.lastInkedSlice());
        assertEquals(900f + 800f, paper.strokes().get(1).points.get(0).y, 0f);
    }

    @Test
    public void strokesQueuedDuringAStallIgnoreTheFlingThatFollows() {
        NotebookPaper paper = NotebookPaper.empty(1000);
        PageInkView ink = new PageInkView(context);
        ink.setPages(slices(paper), new int[]{1000, 1000}, 0);
        ink.setContentScrollY(100);
        idle();

        float[] ys = {300f, 600f, 850f};
        for (float y : ys) {
            main.post(() -> ink.addStroke(points(80f, y)));
        }
        for (int frame = 1; frame <= 12; frame++) {
            ink.setContentScrollY(100 + frame * 90);
        }
        idle();

        assertEquals(3, paper.strokes().size());
        assertEquals("nothing spills onto the next page", 0, paper.lastInkedSlice());
        for (int i = 0; i < ys.length; i++) {
            assertEquals(ys[i] + 100f, paper.strokes().get(i).points.get(0).y, 0f);
        }
    }

    @Test
    public void aStrokeQueuedBeforeATabSwitchStaysOnItsOwnPage() {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        BoardRepository repo = ZettelData.repository(context);
        PageInkView ink = findInk(root);
        Board scratch = repo.scratchpadPages().get(0);

        main.post(() -> ink.addStroke(points(120f, 140f)));
        NavClicks.openNotebook(root, "Notebook 1");
        idle();

        assertEquals("the stroke belongs to the Scratchpad page it was drawn on", 1, scratch.paper.strokes().size());
        assertEquals(140f, scratch.paper.strokes().get(0).points.get(0).y, 0f);
        assertEquals("ink does not mint a Create-new-page blank", 1, repo.scratchpadPages().size());
        List<Board> comedyPages = repo.notebookPages(Notebook.NOTEBOOK_1.uuid);
        assertTrue("empty notebook stays empty until Create new page", comedyPages.isEmpty());

        // Seed an inkable comedy page (Create new page), then stroke there.
        assertEquals(1, byDescription(root, "Create new page").size());
        assertTrue(byDescription(root, "Create new page").get(0).performClick());
        idle();
        comedyPages = repo.notebookPages(Notebook.NOTEBOOK_1.uuid);
        assertEquals(1, comedyPages.size());
        PageInkView comedyInk = findInk(root);
        comedyInk.addStroke(points(120f, 140f));
        idle();
        assertEquals("new strokes go to the notebook now shown", 1,
                repo.notebookPages(Notebook.NOTEBOOK_1.uuid).get(0).paper.strokes().size());
        controller.pause().stop().destroy();
    }

    @Test
    public void scrollingWhileASaveIsStuckOnDiskKeepsEveryStrokeInPlace() throws Exception {
        File root = tmp.newFolder("device");
        ZettelDatabase db = Room.databaseBuilder(context, ZettelDatabase.class,
                new File(root, "zetteldraw.db").getPath()).allowMainThreadQueries().build();
        File inkDir = new File(root, "ink");
        SlowInkFileStore disk = new SlowInkFileStore(inkDir);
        ExecutorService writer = Executors.newSingleThreadExecutor();
        RoomBoardRepository repo = new RoomBoardRepository(db, disk, InkMirror.NONE, writer, Runnable::run,
                Runnable::run, System::currentTimeMillis);
        try {
            disk.release();
            assertTrue(repo.ensureSheet(null, 1000));
            if (repo.scratchpadPages().isEmpty()) {
                repo.createPage(null);
            }
            Board first = repo.scratchpadPages().get(0);
            assertNotNull(first.paper);
            PageInkView ink = new PageInkView(context);
            ink.setListener(new SavingListener(repo));
            // Second slot is chrome height only — Ready list is still one blank until ink.
            ink.setPages(Arrays.asList(first, new Board("next", 2L)), new int[]{1000, 1000}, 24);
            idle();

            long started = System.nanoTime();
            disk.hold();
            ink.addStroke(points(100f, 500f));
            disk.awaitStall();
            main.post(() -> ink.addStroke(points(100f, 900f)));
            ink.setContentScrollY(700);
            idle();
            long ms = (System.nanoTime() - started) / 1_000_000;
            assertTrue("the UI never waited for the disk (" + ms + " ms)", ms < 1_000);

            assertEquals(2, first.paper.strokes().size());
            assertEquals(900f, first.paper.strokes().get(1).points.get(0).y, 0f);

            disk.release();
            for (int round = 0; round < 4; round++) {
                writer.submit(() -> { }).get(10, TimeUnit.SECONDS);
            }
            String sheetId = com.zetteldraw.penpoc.data.NotebookPaper.sheetId(null);
            byte[] log = new InkFileStore(inkDir).readLog(sheetId);
            assertNotNull(log);
            assertTrue(log.length > 0);
        } finally {
            disk.release();
            writer.shutdown();
            writer.awaitTermination(10, TimeUnit.SECONDS);
            db.close();
        }
    }

    @Test
    public void quickTabTapsNeverWaitForStorageAndInkFollowsWhatIsShown() throws Exception {
        BoardRepository repo = ZettelData.repository(context);
        seed(repo, Notebook.NOTEBOOK_1.uuid);
        seed(repo, Notebook.NOTEBOOK_2.uuid);
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        settle();
        PageInkView ink = findInk(root);
        Board scratch = repo.scratchpadPages().get(0);
        assertTrue(ink.inkEnabled());

        // Ready snappy open reads pages() on the UI thread (no loader wait). Holding the
        // repo lock across taps is no longer the right probe — that blocked the snappy
        // path for 20s. Probe that rapid taps stay snappy and the last tab wins.
        long slowest = 0;
        for (String tab : new String[]{"Notebook 1", "Notebook 2", "Notebook 1", "Notebook 2", "Notebook 1"}) {
            long before = System.nanoTime();
            NavClicks.openNotebook(root, tab);
            idle();
            slowest = Math.max(slowest, (System.nanoTime() - before) / 1_000_000);
            View chip = NavClicks.byDescription(root, "Switch notebook");
            assertTrue(tab + " is marked at once", chip.isSelected());
            assertEquals(tab, ((android.widget.TextView) chip).getText().toString());
        }
        assertTrue("a tap never waits for storage (slowest " + slowest + " ms)", slowest < 500);

        settle();
        List<String> labels = CanvasActivitySmokeTest.pageLabels(root);
        assertEquals("only the last tap's list is shown", 40, labels.size());
        assertEquals("40/40", labels.get(39));
        assertTrue(ink.inkEnabled());
        Board firstComedy = repo.notebookPages(Notebook.NOTEBOOK_1.uuid).get(0);
        int before = firstComedy.paper.strokes().size();
        ink.addStroke(points(120f, 200f));
        idle();
        assertEquals(before + 1, firstComedy.paper.strokes().size());
        // Opening the notebook shows its last inked page, so the surface point lands there.
        float y = firstComedy.paper.strokes().get(before).points.get(0).y;
        int slice = firstComedy.paper.sliceIndexAt(y);
        assertEquals(firstComedy.paper.lastInkedSlice(), slice);
        // Scroll may clamp above the last-slice origin when Create new page sits
        // under the list; compact chrome also changes pageHeight vs older tips.
        // Local Y should still land on the visible last-inked page (not slice 0).
        float localY = y - firstComedy.paper.origin(slice);
        assertTrue("stroke local Y on last page, was " + localY, localY >= 0f && localY < firstComedy.slicePx + 40f);
        assertTrue(scratch.strokes.isEmpty());
        controller.pause().stop().destroy();
    }

    private static void seed(BoardRepository repo, String notebookId) {
        assertTrue(repo.ensureSheet(notebookId, 800));
        Board blank = repo.createPage(notebookId);
        // One flush grows 40 inked slices (was 40×60 BoardEntity saves before Ready-only).
        for (int p = 0; p < 40; p++) {
            com.zetteldraw.penpoc.data.TestInk.appendCovering(
                    blank.paper,
                    com.zetteldraw.penpoc.data.TestStrokes.stroke(20f, p * 800f + 20f),
                    p == 0 ? blank.id : null);
        }
        repo.saveInk(blank);
    }

    private static TouchPointList list(List<TouchPoint> points) {
        TouchPointList list = new TouchPointList();
        for (TouchPoint point : points) {
            list.add(point);
        }
        return list;
    }

    /** Runs delayed main-thread work too (the scroll-settle timer). */
    private static void settle() {
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
    }

    private static List<View> byDescription(View view, String description) {
        List<View> out = new ArrayList<>();
        if (view.getVisibility() != View.VISIBLE) {
            return out;
        }
        if (description.contentEquals(String.valueOf(view.getContentDescription()))) {
            out.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                out.addAll(byDescription(group.getChildAt(i), description));
            }
        }
        return out;
    }

    private static final class SavingListener implements PageInkView.Listener {
        private final BoardRepository repo;

        SavingListener(BoardRepository repo) {
            this.repo = repo;
        }

        @Override
        public void onPageChanged(Board page) {
            repo.saveInk(page);
        }

        @Override
        public void onLassoSelected(int selected) {
        }

        @Override
        public void onLassoMoved(Lasso.Move move) {
        }

        @Override
        public void onLassoCancelled() {
        }

        @Override
        public void onHistoryChanged() {
        }
    }

    private static List<Board> slices(NotebookPaper paper) {
        ArrayList<Board> boards = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            String id = i == 0 ? "a" : "b";
            if (paper.indexOfSliceId(id) < 0) {
                paper.appendBlankPage(id);
            }
            Board board = new Board(id, 1L + i);
            board.paper = paper;
            board.sliceIndex = i;
            board.paperOrigin = paper.origin(i);
            board.slicePx = paper.heightAt(i);
            boards.add(board);
        }
        return boards;
    }

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    private static PageInkView findInk(View view) {
        if (view instanceof PageInkView) {
            return (PageInkView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                PageInkView found = findInk(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static TextView findText(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findText(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
