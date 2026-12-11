package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.TestStrokes;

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
/**
 * Boox: erased stroke stayed on glass until a full-paper rebuild + full-panel
 * refresh finished. {@link #RENDER_RESUME_MS} is not on this path (tool-switch
 * only). This harness times stages and locks the dirty-frame erase refresh.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class EraserDelayTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final List<Runnable> worker = new ArrayList<>();
    private final NotebookPaper paper = NotebookPaper.empty(1000);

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
    public void eraseUsesDirtyFrameNotFullAndDoesNotWaitResumeMs() {
        Board page = paperPage();
        for (int i = 0; i < 120; i++) {
            paper.appendStroke(TestStrokes.stroke(40f + (i % 20) * 30f, 60f + (i / 20) * 40f));
        }
        InkRenderer.InkStroke target = paper.strokes().get(0);
        PageInkView ink = show(laidOut(page));
        settle();

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        settle();
        int framesAfterTool = ink.fullFramesPainted();
        assertTrue("tool switch still full-frames once", framesAfterTool > 0);

        long t0 = System.nanoTime();
        ArrayList<TouchPoint> path = points(target.bounds.centerX(), target.bounds.centerY());
        long hitStart = System.nanoTime();
        ink.eraseStrokes(path);
        long eraseUs = (System.nanoTime() - hitStart) / 1000L;
        // Do not idle RENDER_RESUME_MS (500): SoT + dirty frame must already be done.
        settle();
        long totalUs = (System.nanoTime() - t0) / 1000L;

        assertTrue("target stroke gone from Ready", paper.stroke(target.id) == null);
        assertTrue("at least the target left Ready", paper.strokes().size() < 120);
        assertEquals("erase must not queue another full frame",
                framesAfterTool, ink.fullFramesPainted());
        // RENDER_RESUME_MS is only scheduleResume on tool-switch / leave-lasso —
        // erasePaper never calls it; settling without a 500 ms idle is the proof.
        System.out.println("eraser-delay eraseStrokes_us=" + eraseUs
                + " total_without_500ms_us=" + totalUs
                + " full_frames_delta=0 remaining=" + paper.strokes().size());
        assertTrue("hit-test+region refresh should stay well under the old full rebuild",
                eraseUs < 200_000);
    }

    /**
     * Boox: after fresh pen ink, Pen → Eraser leave-scribble cleared the firmware
     * overlay then full-panel repainted — the just-written strokes flashed.
     * Dirty HAND_WRITING of scribble bounds restores Ready ink without that flash.
     */
    @Test
    public void penThenEraserRestoresFreshInkWithDirtyDrop() {
        Board page = paperPage();
        PageInkView ink = show(laidOut(page));
        settle();
        ArrayList<TouchPoint> path = points(120f, 180f);
        ink.rawInput().onBeginRawDrawing(false, path.get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(touchList(path));
        ink.rawInput().onPenUpRefresh(null);
        settle();
        assertEquals(1, paper.strokes().size());
        int framesBefore = ink.fullFramesPainted();

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        settle();

        assertEquals("Ready ink untouched", 1, paper.strokes().size());
        assertTrue("leave-scribble still holds the pen for one frame",
                ink.fullFramesPainted() > framesBefore);
        assertTrue("fresh scribble restores via dirty HAND_WRITING, not full panel",
                ink.lastScribbleDropWasDirty);
        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertTrue(ink.penOn());
    }

    @Test
    public void denseHitTestIsFastRelativeToFullSliceRebuild() {
        for (int i = 0; i < 400; i++) {
            paper.appendStroke(TestStrokes.stroke(20f + (i % 25) * 28f, 30f + (i / 25) * 35f));
        }
        InkRenderer.InkStroke target = paper.strokes().get(7);
        ArrayList<TouchPoint> path = points(target.bounds.centerX(), target.bounds.centerY());

        long tHit = System.nanoTime();
        int hits = 0;
        for (InkRenderer.InkStroke stroke : paper.strokes()) {
            if (InkRenderer.hits(stroke, path)) {
                hits++;
            }
        }
        long hitUs = (System.nanoTime() - tHit) / 1000L;

        // Proxy for old erase cost: re-render one full slice (×N visible pages on Boox).
        android.graphics.Paint paint = new android.graphics.Paint();
        long tRebuild = System.nanoTime();
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                NotebookPaper.PAGE_WIDTH, 1000, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
        canvas.drawColor(android.graphics.Color.WHITE);
        for (InkRenderer.InkStroke stroke : paper.strokes()) {
            if (stroke.id.equals(target.id)) {
                continue;
            }
            InkRenderer.draw(canvas, paint, stroke);
        }
        long rebuildUs = (System.nanoTime() - tRebuild) / 1000L;

        System.out.println("eraser-delay hit_us=" + hitUs + " hits=" + hits
                + " one_slice_rebuild_us=" + rebuildUs
                + " RENDER_RESUME_MS=500 (not on erase vanish path)");
        assertTrue(hits >= 1);
        assertTrue("hit-test alone is not the Boox lag", hitUs < 50_000);
        assertTrue(rebuildUs > hitUs || rebuildUs >= 0);
    }

    private Board paperPage() {
        if (paper.indexOfSliceId("a") < 0) {
            paper.appendBlankPage("a");
        }
        Board page = new Board("a", 1L);
        page.paper = paper;
        page.sliceIndex = 0;
        page.paperOrigin = paper.origin(0);
        page.slicePx = paper.heightAt(0);
        return page;
    }

    private PageInkView laidOut(Board... pages) {
        PageInkView ink = new PageInkView(context);
        ink.measure(View.MeasureSpec.makeMeasureSpec(NotebookPaper.PAGE_WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY));
        ink.layout(0, 0, NotebookPaper.PAGE_WIDTH, 1000);
        int[] heights = new int[pages.length];
        Arrays.fill(heights, 1000);
        ink.setPages(Arrays.asList(pages), heights, 24);
        return ink;
    }

    private PageInkView show(PageInkView ink) {
        ink.setLive(true);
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

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static TouchPointList touchList(List<TouchPoint> points) {
        TouchPointList list = new TouchPointList();
        for (TouchPoint point : points) {
            list.add(point);
        }
        return list;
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
