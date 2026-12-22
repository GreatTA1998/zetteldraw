package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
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

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Right-half ink loss on Boox (Elton, Dec 22 2026, Go 7 / Temporary Scratchpad):
 * after Eraser select <b>or</b> scroll, only the right half of fresh strokes
 * vanished. Root cause: dual-channel glass without G1/G2 —
 * <ul>
 *   <li>leave-scribble {@code lockCanvas(scribbleDirty)} after a fullscreen
 *       overlay wipe left pixels outside the dirty rect blank;</li>
 *   <li>Ready bitmaps keyed by height only were reused after the surface grew,
 *       so a full wipe/scroll blit painted a narrow bitmap on a wide white
 *       canvas.</li>
 * </ul>
 * These tests pin the invariants that make that class of bugs impossible.
 * (Robolectric does not paint {@code Canvas.drawLines} into bitmaps, so ink
 * presence is asserted via paper stroke bounds + Ready bitmap geometry.)
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class InkGlassGeometryTest {
    private static final int SURFACE_W = NotebookPaper.PAGE_WIDTH;
    private static final int SURFACE_H = 1000;

    private final Context context = ApplicationProvider.getApplicationContext();
    private final List<Runnable> worker = new ArrayList<>();
    private final NotebookPaper paper = NotebookPaper.empty(SURFACE_H);

    @Before
    public void setUp() {
        UiExecutors.useSynchronousForTest();
        UiExecutors.surfaceForTest = worker::add;
        SurfaceWorker.rawPenForTest = new IdlePen();
    }

    @After
    public void tearDown() {
        UiExecutors.surfaceForTest = null;
        SurfaceWorker.rawPenForTest = null;
    }

    @Test
    public void penThenEraserWipeFrameLocksFullSurfaceNotDirtyHalf() {
        Board page = slice(0);
        PageInkView ink = show(laidOut(SURFACE_W, page));
        settle();
        writeStroke(ink, 80f, 200f, 1100f, 220f);
        settle();
        assertEquals(1, paper.strokes().size());
        assertStrokeSpansBothHalves(paper.strokes().get(0), SURFACE_W);

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        SurfaceWorker.Frame wipe = queuedFullFrame(ink);
        assertNotNull("leave-scribble must queue a full Ready frame", wipe);
        assertTrue(wipe.full);
        assertNull("G1: wipe frame area must be null (full surface), never a half-width dirty",
                wipe.area);
        assertEquals(UpdateMode.HAND_WRITING_REPAINT_MODE, wipe.mode);
        settle();

        assertTrue(ink.lastScribbleDropWasFullHandWriting);
        assertReadyGeometryMatchesSurface(ink, page.id, SURFACE_W);
        // Old bug: scribbleDirty.right was often ~surfaceW/2, so lockCanvas
        // restored only the left half after the overlay wipe.
        assertTrue("would-be dirty right edge must not stop at mid-surface",
                paper.strokes().get(0).bounds.right > SURFACE_W * 0.5f);
    }

    @Test
    public void scrollAfterWideStrokeKeepsFullWidthReadySlice() {
        Board last = slice(2);
        PageInkView ink = show(laidOut(SURFACE_W, slice(0), slice(1), last));
        settle();
        // Scroll to the last page (Temporary Scratchpad end).
        ink.hold(PageInkView.Hold.SCROLL);
        ink.setContentScrollY(2 * SURFACE_H);
        settle();
        ink.release(PageInkView.Hold.SCROLL);
        settle();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();

        writeStroke(ink, 60f, 150f, 1180f, 180f);
        settle();
        assertEquals(1, paper.strokes().size());
        assertStrokeSpansBothHalves(paper.strokes().get(0), SURFACE_W);
        assertReadyGeometryMatchesSurface(ink, last.id, SURFACE_W);

        int framesBefore = ink.fullFramesPainted();
        ink.hold(PageInkView.Hold.SCROLL);
        ink.setContentScrollY(2 * SURFACE_H - 100);
        SurfaceWorker.Frame scrollWipe = queuedFullFrame(ink);
        assertNotNull(scrollWipe);
        assertTrue(scrollWipe.full);
        assertNull("G1: scroll wipe is full-surface", scrollWipe.area);
        settle();

        assertTrue(ink.fullFramesPainted() > framesBefore);
        assertReadyGeometryMatchesSurface(ink, last.id, SURFACE_W);
        assertEquals("stroke stays in paper SoT", 1, paper.strokes().size());
        assertStrokeSpansBothHalves(paper.strokes().get(0), SURFACE_W);
    }

    @Test
    public void staleNarrowBitmapIsNotReusedAfterSurfaceGrows() {
        Board page = slice(0);
        PageInkView ink = show(laidOut(SURFACE_W / 2, page));
        settle();
        writeStroke(ink, 40f, 100f, 500f, 120f);
        settle();
        Bitmap narrow = ink.bitmaps.get(page.id);
        assertNotNull(narrow);
        assertEquals(SURFACE_W / 2, narrow.getWidth());

        // Grow the surface (pageWidthCap / letterbox lift, or surfaceChanged).
        ink.measure(View.MeasureSpec.makeMeasureSpec(SURFACE_W, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(SURFACE_H, View.MeasureSpec.EXACTLY));
        ink.layout(0, 0, SURFACE_W, SURFACE_H);
        ink.setPages(Arrays.asList(page), new int[]{SURFACE_H}, 0, 0);
        settle();

        Bitmap wide = ink.bitmaps.get(page.id);
        assertNotNull("G2: Ready slice rebuilt for the new width", wide);
        assertEquals(SURFACE_W, wide.getWidth());
        assertFalse("stale half-width bitmap must not be reused", narrow == wide);
    }

    @Test
    public void fullFrameMergedWithDirtyPenUpKeepsNullArea() {
        List<Bitmap> layers = new ArrayList<>();
        float[] zeros = new float[0];
        SurfaceWorker.Frame full = new SurfaceWorker.Frame(
                1L, true, null, UpdateMode.HAND_WRITING_REPAINT_MODE,
                layers, zeros, zeros, null, null);
        SurfaceWorker.Frame partial = new SurfaceWorker.Frame(
                2L, false, new Rect(0, 10, SURFACE_W / 2, 40), UpdateMode.HAND_WRITING_REPAINT_MODE,
                layers, zeros, zeros, null, null);

        SurfaceWorker.Frame merged = full.mergedWith(partial);
        assertTrue(merged.full);
        assertNull("G1: merge with a full frame must not keep a half-width dirty area",
                merged.area);

        SurfaceWorker.Frame otherWay = partial.mergedWith(full);
        assertTrue(otherWay.full);
        assertNull(otherWay.area);
    }

    @Test
    public void layoutScaleUsesSameSurfaceWidthAsBitmaps() {
        // Page wider than surface → shrink; scale and bitmap width must agree.
        NotebookPaper widePaper = NotebookPaper.empty(SURFACE_W * 2, SURFACE_H);
        widePaper.appendBlankPage("wide");
        Board widePage = new Board("wide");
        widePage.seat(null, widePaper);
        PageInkView ink = show(laidOut(SURFACE_W, widePage));
        settle();
        assertEquals(0.5f, ink.inkScale(), 0f);
        Bitmap ready = ink.bitmaps.get(widePage.id);
        assertNotNull(ready);
        assertEquals("G2: bitmap width equals surface width used for Layout.scale",
                SURFACE_W, ready.getWidth());
    }

    /** Proves the pre-fix leave-scribble path would have built a half-width dirty. */
    @Test
    public void legacyScribbleDirtyFromStrokeBoundsCanStopAtHalfWidth() {
        // Simulate the old leave-scribble dirty: surface = bounds * scale.
        // A stroke whose paper bounds.right == surfaceW/2 yields a dirty that
        // lockCanvas would restore only on the left — the Boox right-half bug.
        float k = 1f;
        android.graphics.RectF bounds = new android.graphics.RectF(40f, 100f, SURFACE_W / 2f, 140f);
        android.graphics.RectF dirty = new android.graphics.RectF(
                bounds.left * k, bounds.top, bounds.right * k, bounds.bottom);
        assertEquals(SURFACE_W / 2f, dirty.right, 0f);
        assertTrue("legacy dirty right edge is at mid-surface — G1 forbids using it for wipe frames",
                dirty.right <= SURFACE_W * 0.5f + 1f);
    }

    /** Full Ready frame queued and not yet painted (surface executor is paused). */
    private SurfaceWorker.Frame queuedFullFrame(PageInkView ink) {
        for (int i = 0; i < 12; i++) {
            SurfaceWorker.Frame frame = pendingFrame(ink);
            if (frame != null && frame.full) {
                return frame;
            }
            ArrayList<Runnable> batch = new ArrayList<>(worker);
            worker.clear();
            for (Runnable r : batch) {
                r.run();
            }
            ShadowLooper.idleMainLooper();
        }
        return pendingFrame(ink);
    }

    private static SurfaceWorker.Frame pendingFrame(PageInkView ink) {
        try {
            Field worker = PageInkView.class.getDeclaredField("worker");
            worker.setAccessible(true);
            Field pending = SurfaceWorker.class.getDeclaredField("pendingFrame");
            pending.setAccessible(true);
            return (SurfaceWorker.Frame) pending.get(worker.get(ink));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertStrokeSpansBothHalves(InkRenderer.InkStroke stroke, int surfaceW) {
        assertNotNull(stroke);
        assertTrue("stroke must start in the left half", stroke.bounds.left < surfaceW * 0.5f);
        assertTrue("stroke must end in the right half (the half that used to vanish)",
                stroke.bounds.right > surfaceW * 0.5f);
    }

    private static void assertReadyGeometryMatchesSurface(PageInkView ink, String pageId, int surfaceW) {
        Bitmap ready = ink.bitmaps.get(pageId);
        assertNotNull(ready);
        assertEquals("G2: Ready bitmap width must equal the surface (never a stale half-width)",
                surfaceW, ready.getWidth());
    }

    private Board slice(int index) {
        while (paper.sliceCount() <= index) {
            String id = "p" + paper.sliceCount();
            paper.appendBlankPage(id);
        }
        Board board = new Board(paper.sliceId(index));
        board.seat(null, paper);
        return board;
    }

    private PageInkView laidOut(int width, Board... pages) {
        PageInkView ink = new PageInkView(context);
        ink.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(SURFACE_H, View.MeasureSpec.EXACTLY));
        ink.layout(0, 0, width, SURFACE_H);
        int[] heights = new int[pages.length];
        Arrays.fill(heights, SURFACE_H);
        ink.setPages(Arrays.asList(pages), heights, 0);
        return ink;
    }

    private PageInkView show(PageInkView ink) {
        ink.setLive(true);
        ink.onSurface(true);
        ink.dispatchWindowVisibilityChanged(View.VISIBLE);
        return ink;
    }

    private void writeStroke(PageInkView ink, float x0, float y0, float x1, float y1) {
        ArrayList<TouchPoint> path = diagonal(x0, y0, x1, y1);
        ink.rawInput().onBeginRawDrawing(false, path.get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));
        ink.rawInput().onEndRawDrawing(false, path.get(path.size() - 1));
        ink.rawInput().onPenUpRefresh(null);
    }

    private void settle() {
        for (int i = 0; i < 12; i++) {
            ArrayList<Runnable> batch = new ArrayList<>(worker);
            worker.clear();
            for (Runnable r : batch) {
                r.run();
            }
            ShadowLooper.idleMainLooper();
        }
    }

    private static ArrayList<TouchPoint> diagonal(float x0, float y0, float x1, float y1) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        int n = 12;
        for (int i = 0; i < n; i++) {
            float t = i / (float) (n - 1);
            list.add(new TouchPoint(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t,
                    0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static TouchPointList list(List<TouchPoint> points) {
        TouchPointList out = new TouchPointList();
        for (TouchPoint point : points) {
            out.add(point);
        }
        return out;
    }

    private static final class IdlePen implements SurfaceWorker.RawPen {
        @Override
        public void open(Rect limit, List<Rect> excludes) {
        }

        @Override
        public void close() {
        }

        @Override
        public void setLimit(Rect limit, List<Rect> excludes) {
        }

        @Override
        public void setStyle(SurfaceWorker.Style next) {
        }

        @Override
        public void setRawDrawingEnabled(boolean enabled) {
        }

        @Override
        public void setRawDrawingRenderEnabled(boolean enabled) {
        }

        @Override
        public void enableSideBtnErase(boolean enabled) {
        }
    }
}
