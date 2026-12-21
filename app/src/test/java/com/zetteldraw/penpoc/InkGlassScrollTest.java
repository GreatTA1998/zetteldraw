package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.api.device.epd.UpdateMode;
import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.zetteldraw.penpoc.data.NotebookPaper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Glass ownership under scroll: firmware overlay vs SurfaceView Ready bitmaps.
 * Strokes must not vanish from glass when scroll wipes the overlay, bounces at
 * the end stop, or races a pen-up partial with a full Ready frame.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = IdleSurfaceViewShadow.class)
public class InkGlassScrollTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final List<Runnable> worker = new ArrayList<>();
    private final Pen pen = new Pen();
    private final NotebookPaper paper = NotebookPaper.empty(1000);

    @Before
    public void setUp() {
        UiExecutors.useSynchronousForTest();
        UiExecutors.surfaceForTest = worker::add;
        SurfaceWorker.rawPenForTest = pen;
    }

    @After
    public void tearDown() {
        UiExecutors.surfaceForTest = null;
        SurfaceWorker.rawPenForTest = null;
    }

    @Test
    public void scrollAtSameYStillRepaintsAfterOverlayWipe() {
        Board page = slice(0);
        PageInkView ink = show(laidOut(page));
        settle();
        writeStroke(ink, 120f, 180f);
        settle();
        assertEquals(1, paper.strokes().size());
        int framesBefore = ink.fullFramesPainted();

        // End-stop bounce: Hold.SCROLL wipes the overlay, scrollY unchanged.
        ink.hold(PageInkView.Hold.SCROLL);
        ink.setContentScrollY(0);
        settle();

        assertTrue("Ready frame must land after a wipe even when mapsLike",
                ink.fullFramesPainted() > framesBefore);
        assertEquals("stroke stays in Ready paper", 1, paper.strokes().size());
        assertFalse(ink.penOn());

        ink.release(PageInkView.Hold.SCROLL);
        settle();
        assertTrue("reader returns once the Ready frame is up", ink.penOn());
        assertFalse("EPD settle gates live render after scroll wipe", pen.render);
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(pen.render);
    }

    @Test
    public void penUpPartialIsIgnoredWhileScrollOwnsTheGlass() {
        Board page = slice(0);
        PageInkView ink = show(laidOut(page, slice(1)));
        settle();
        writeStroke(ink, 100f, 200f);
        int framesBefore = ink.fullFramesPainted();

        ink.hold(PageInkView.Hold.SCROLL);
        ink.setContentScrollY(400);
        // Late pen-up while scroll remaps: must not queue a partial lockCanvas.
        ink.rawInput().onPenUpRefresh(new android.graphics.RectF(80f, 180f, 140f, 220f));
        settle();

        assertTrue(ink.fullFramesPainted() > framesBefore);
        assertEquals(1, paper.strokes().size());
        assertEquals(200f, paper.strokes().get(0).points.get(0).y, 0f);

        ink.release(PageInkView.Hold.SCROLL);
        settle();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(ink.penOn());
        assertTrue(pen.render);
        assertEquals("stroke still at pen-down page after scroll+ignored pen-up",
                1, paper.strokes().size());
    }

    @Test
    public void scrollRemapWaitsForEpdSettleBeforeLiveRender() {
        PageInkView ink = show(laidOut(slice(0), slice(1)));
        settle();
        writeStroke(ink, 80f, 900f);
        settle();

        ink.hold(PageInkView.Hold.SCROLL);
        ink.setContentScrollY(800);
        settle();
        ink.release(PageInkView.Hold.SCROLL);
        settle();

        assertTrue(ink.penOn());
        assertFalse("same RENDER_RESUME_MS gate as Pen→Lasso", pen.render);
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        settle();
        assertFalse(pen.render);
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(pen.render);
    }

    @Test
    public void penUpStillRepaintsAfterMenuOverlay() {
        assertPenUpRepaintsAfter(ink -> {
            ink.hold(PageInkView.Hold.OVERLAY);
            settle();
            ink.release(PageInkView.Hold.OVERLAY);
        });
    }

    @Test
    public void penUpStillRepaintsAfterLoadingHold() {
        assertPenUpRepaintsAfter(ink -> {
            ink.hold(PageInkView.Hold.LOADING);
            settle();
            ink.release(PageInkView.Hold.LOADING);
        });
    }

    @Test
    public void penUpStillRepaintsAfterRestoringHold() {
        assertPenUpRepaintsAfter(ink -> {
            ink.hold(PageInkView.Hold.RESTORING);
            settle();
            ink.release(PageInkView.Hold.RESTORING);
        });
    }

    @Test
    public void penUpStillRepaintsAfterPauseResume() {
        assertPenUpRepaintsAfter(ink -> {
            ink.pauseLive();
            settle();
            ink.resumeLive();
        });
    }

    /**
     * Raw-off on overlay / load / restore / pause must not strand a later
     * pen-up: after the hold lifts and the Ready blit lands, a new stroke's
     * {@code onPenUpRefresh} still queues a SurfaceView frame, and the stroke
     * written before the hold stays in paper.
     */
    private void assertPenUpRepaintsAfter(java.util.function.Consumer<PageInkView> interrupt) {
        Board page = slice(0);
        PageInkView ink = show(laidOut(page));
        settle();
        writeStroke(ink, 120f, 180f);
        settle();
        assertEquals(1, paper.strokes().size());

        interrupt.accept(ink);
        settle();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue("pen returns after the interrupt", ink.penOn());
        assertEquals("pre-interrupt stroke stays in Ready paper", 1, paper.strokes().size());

        ArrayList<TouchPoint> path = points(140f, 220f);
        ink.rawInput().onBeginRawDrawing(false, path.get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));
        ink.rawInput().onEndRawDrawing(false, path.get(path.size() - 1));
        settle();
        assertEquals(2, paper.strokes().size());
        int workerBefore = worker.size();
        ink.rawInput().onPenUpRefresh(new android.graphics.RectF(120f, 200f, 180f, 250f));
        ShadowLooper.idleMainLooper();
        assertTrue("onPenUpRefresh must queue a SurfaceView repaint after the interrupt",
                worker.size() > workerBefore);
        settle();
    }

    @Test
    public void fullFrameMergedWithPenUpKeepsFullUpdateMode() {
        List<android.graphics.Bitmap> layers = new ArrayList<>();
        float[] zeros = new float[0];
        SurfaceWorker.Frame full = new SurfaceWorker.Frame(
                10L, true, null, null, layers, zeros, zeros, null, new Paint());
        SurfaceWorker.Frame penUp = new SurfaceWorker.Frame(
                11L, false, new Rect(10, 20, 30, 40), UpdateMode.HAND_WRITING_REPAINT_MODE,
                layers, zeros, zeros, null, new Paint());

        SurfaceWorker.Frame merged = full.mergedWith(penUp);
        assertTrue(merged.full);
        assertEquals(10L, merged.id);
        assertNull("partial must not downgrade a full scroll paint's EPD mode", merged.mode);
        assertNull(merged.area);

        SurfaceWorker.Frame mergedOtherWay = penUp.mergedWith(full);
        assertTrue(mergedOtherWay.full);
        assertEquals(10L, mergedOtherWay.id);
        assertNull(mergedOtherWay.mode);
        assertNull(mergedOtherWay.area);
    }

    private Board slice(int index) {
        while (paper.sliceCount() <= index) {
            String id = paper.sliceCount() == index ? "p" + index : ("pad-" + paper.sliceCount());
            paper.appendBlankPage(id);
        }
        Board board = new Board(paper.sliceId(index));
        board.seat(null, paper);
        return board;
    }

    private PageInkView laidOut(Board... pages) {
        PageInkView ink = new PageInkView(context);
        ink.measure(View.MeasureSpec.makeMeasureSpec(NotebookPaper.PAGE_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY));
        ink.layout(0, 0, NotebookPaper.PAGE_WIDTH, 1000);
        int[] heights = new int[pages.length];
        Arrays.fill(heights, 1000);
        ink.setPages(Arrays.asList(pages), heights, 0);
        ink.setLive(true);
        return ink;
    }

    private PageInkView show(PageInkView ink) {
        ink.onSurface(true);
        ink.dispatchWindowVisibilityChanged(View.VISIBLE);
        return ink;
    }

    private void settle() {
        for (int i = 0; i < 10; i++) {
            ArrayList<Runnable> batch = new ArrayList<>(worker);
            worker.clear();
            for (Runnable r : batch) {
                r.run();
            }
            ShadowLooper.idleMainLooper();
        }
    }

    private void writeStroke(PageInkView ink, float x, float y) {
        ArrayList<TouchPoint> path = points(x, y);
        ink.rawInput().onBeginRawDrawing(false, path.get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));
        ink.rawInput().onEndRawDrawing(false, path.get(path.size() - 1));
        ink.rawInput().onPenUpRefresh(null);
    }

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static TouchPointList list(List<TouchPoint> points) {
        TouchPointList list = new TouchPointList();
        for (TouchPoint point : points) {
            list.add(point);
        }
        return list;
    }

    private static final class Pen implements SurfaceWorker.RawPen {
        boolean raw;
        boolean brush;
        boolean render;

        @Override
        public void open(Rect limit, List<Rect> excludes) {
            raw = false;
        }

        @Override
        public void close() {
            raw = false;
        }

        @Override
        public void setLimit(Rect limit, List<Rect> excludes) {
        }

        @Override
        public void setStyle(SurfaceWorker.Style next) {
            brush = next.brush;
            render = next.render;
        }

        @Override
        public void setRawDrawingEnabled(boolean enabled) {
            raw = enabled;
            if (enabled) {
                brush = true;
                render = true;
            }
        }

        @Override
        public void setRawDrawingRenderEnabled(boolean enabled) {
            render = enabled;
        }

        @Override
        public void enableSideBtnErase(boolean enabled) {
        }
    }
}
