package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.TouchHelper;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.TestStrokes;
import com.zetteldraw.penpoc.data.ZettelData;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * {@code setRawDrawingEnabled(true)} restores the default pen. These tests fail
 * if that enable lands after the eraser switches, or if a stroke already down
 * is reclassified when the tool changes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class ToolSwitchTest {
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
    public void eraserSnapshotLeavesBrushAndRenderOffWithNoEnableAfterThem() {
        PageInkView ink = show(laidOut(new Board("a")));
        settle();
        assertTrue(ink.penOn());
        assertTrue(pen.raw);
        assertTrue(pen.brush);
        assertTrue(pen.render);

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        // A full bitmap frame holds the pen off until frozen ink is re-pushed
        // (scribble render just dropped). After that frame, drawing comes back on.

        settle();
        assertTrue("raw drawing stays on for an eraser drag once the frame is up", ink.penOn());
        assertTrue(pen.raw);
        assertFalse(pen.brush);
        assertFalse(pen.render);
        assertTrue("the eraser switches are written, and no enable follows them",
                pen.lastEnable < pen.lastOffSwitches);

        ink.setTool(PageInkView.Tool.PEN);
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(ink.penOn());
        assertTrue(pen.raw);
        assertTrue(pen.brush);
        assertTrue(pen.render);
        assertTrue(pen.lastStyle > pen.lastEnable);
    }

    /**
     * Regression (Elton, v186–v190): Pen → strokes → Lasso made every stroke vanish
     * from the glass. The repaint must land before live ink paints again, and the
     * stylus must still be read meanwhile.
     */
    @Test
    public void penToLassoRepaintsThenWaitsBeforeLiveInkPaintsAgain() {
        Board page = paperPage();
        PageInkView ink = show(laidOut(page));
        settle();
        ink.rawInput().onBeginRawDrawing(false, points(100f, 100f).get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(list(points(100f, 100f)));
        ink.rawInput().onPenUpRefresh(null);
        settle();
        assertEquals(1, paper.strokes().size());
        int framesBefore = ink.fullFramesPainted();

        ink.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue("frozen ink is repainted", ink.fullFramesPainted() > framesBefore);
        assertTrue("live scribble restores via full-surface HAND_WRITING wipe (G1)",
                ink.lastScribbleDropWasFullHandWriting);
        assertTrue("the stylus is read right after the repaint", ink.penOn());
        assertTrue(pen.raw);
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
        assertFalse("live ink waits for the repaint to land", pen.render);
        assertTrue(pen.lastStyle > pen.lastEnable);

        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(pen.raw);
        assertTrue("the lasso dash paints live once the panel has settled", pen.render);
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
        assertTrue("render came back through a style write, not an enable", pen.lastStyle > pen.lastEnable);
    }

    @Test
    public void penToLassoAppliesEvenWhenThePenStyleIsCachedAndDrawingIsOff() {
        PageInkView ink = show(laidOut(new Board("a")));
        settle();
        assertEquals(TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);
        assertTrue(pen.raw);

        ink.hold(PageInkView.Hold.SCROLL);
        settle();
        assertFalse(ink.penOn());
        assertEquals(TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);

        ink.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(PageInkView.Tool.LASSO, ink.tool());
        assertEquals("a cached pen style must not skip the lasso dash",
                TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
        assertFalse(pen.raw);
        assertTrue(pen.lastStyle > pen.lastEnable);

        ink.release(PageInkView.Hold.SCROLL);
        settle();
        assertTrue(ink.penOn());
        assertTrue(pen.raw);
        assertFalse("scroll wipe settles like leave-scribble before live render", pen.render);
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue(pen.render);
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
        assertTrue(pen.lastStyle > pen.lastEnable);
    }

    @Test
    public void finishingALassoMoveKeepsLassoToolAndDash() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(200f, 200f));
        PageInkView ink = show(laidOut(page));
        ink.setListener(new PageInkView.Listener() {
            @Override
            public void onPageChanged(Board changed) {
            }

            @Override
            public void onLassoSelected(int selected) {
            }

            @Override
            public void onLassoMoved(Lasso.Move move) {
                // Activity no longer forces Pen after a move (Boox Notes).
            }

            @Override
            public void onLassoCancelled() {
            }

            @Override
            public void onHistoryChanged() {
            }
        });
        settle();
        ink.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        ink.finishLasso(outlineAround(200f, 200f));
        ShadowLooper.idleMainLooper();
        assertTrue("the outline selects the stroke", ink.hasSelection());
        settle();

        touch(ink, MotionEvent.ACTION_DOWN, 210f, 205f);
        touch(ink, MotionEvent.ACTION_MOVE, 260f, 235f);
        touch(ink, MotionEvent.ACTION_UP, 310f, 285f);
        settle();

        assertEquals("after a lasso move the tool stays LASSO", PageInkView.Tool.LASSO, ink.tool());
        assertTrue("selection stays active after move (Notes)", ink.hasSelection());
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
        assertFalse("pen stays paused while the group is still selected", ink.penOn());

        // Tap outside to dismiss, then drawing resumes as Lasso.
        touch(ink, MotionEvent.ACTION_DOWN, 20f, 900f);
        touch(ink, MotionEvent.ACTION_UP, 20f, 900f);
        settle();
        assertFalse(ink.hasSelection());

        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        settle();
        assertTrue("drawing resumes as the lasso", ink.penOn());
        assertTrue(pen.raw);
        assertTrue(pen.brush);
        assertTrue(pen.render);
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);
    }

    @Test
    public void leavingLassoForPenWritesFountainLast() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(200f, 200f));
        PageInkView ink = show(laidOut(page));
        settle();
        ink.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        ink.setTool(PageInkView.Tool.PEN);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals("leaving the lasso replaces the dash before the next stroke",
                TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);
        assertTrue("raw drawing coming back on must not restore the lasso dash",
                pen.lastStyle > pen.lastEnable);
    }

    @Test
    public void sideButtonIsASnapshotChangeAndDoesNotEnableRawDrawing() {
        PageInkView ink = show(laidOut(new Board("a")));
        settle();
        int enable = pen.lastEnable;
        TouchPoint point = points(40f, 40f).get(0);
        ink.rawInput().onBeginRawDrawing(true, point);
        settle();
        assertEquals(enable, pen.lastEnable);
        assertTrue(pen.raw);
        assertTrue(pen.brush);
        assertFalse(pen.render);

        ink.rawInput().onRawDrawingTouchPointListReceived(list(points(40f, 40f)));
        ink.rawInput().onPenUpRefresh(null);
        settle();
        assertEquals(enable, pen.lastEnable);
        assertTrue(pen.brush);
        assertTrue(pen.render);
    }

    @Test
    public void selectingEraserKeepsStrokesAndRepaintsFrozenInk() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(80f, 120f));
        paper.appendStroke(TestStrokes.stroke(220f, 340f));
        paper.appendStroke(TestStrokes.stroke(400f, 500f));
        PageInkView ink = show(laidOut(page));
        settle();
        int framesBefore = ink.fullFramesPainted();
        assertEquals(3, paper.strokes().size());
        assertTrue(pen.render);

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        settle();

        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertEquals("selecting the eraser must not delete strokes", 3, paper.strokes().size());
        assertFalse(pen.brush);
        assertFalse(pen.render);
        assertTrue("turning scribble render off must re-push frozen bitmaps",
                ink.fullFramesPainted() > framesBefore);
        assertTrue("raw drawing stays on so the next erase drag works", ink.penOn());
        assertTrue("leave-scribble always full-surface HAND_WRITING (G1), even without live ink",
                ink.lastScribbleDropWasFullHandWriting);
    }

    /**
     * Elton Boox: after a burst of pen strokes, tapping Eraser made recent strokes
     * vanish from Ready (not undoable). Cause: raw-off drops outstanding
     * TouchPointLists. Defer the scribble drop until every begin has its list.
     */
    @Test
    public void eraserAfterBurstWaitsForOutstandingListsBeforeLeavingScribble() {
        Board page = paperPage();
        PageInkView ink = show(laidOut(page));
        settle();
        assertTrue(pen.raw);

        ArrayList<TouchPointList> pending = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            float x = 80f + i * 40f;
            float y = 120f + i * 50f;
            ArrayList<TouchPoint> path = points(x, y);
            ink.rawInput().onBeginRawDrawing(false, path.get(0));
            ink.rawInput().onEndRawDrawing(false, path.get(0));
            ink.rawInput().onPenUpRefresh(null);
            pending.add(list(path));
        }
        assertEquals("lists still outstanding — nothing in Ready yet", 0, paper.strokes().size());

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertTrue("must not leave scribble while stroke lists are outstanding", pen.raw);
        assertEquals(0, paper.strokes().size());

        for (TouchPointList each : pending) {
            ink.rawInput().onRawDrawingTouchPointListReceived(each);
        }
        ShadowLooper.idleMainLooper();
        settle();

        assertEquals("every burst stroke reaches Ready before eraser raw-off", 5, paper.strokes().size());
        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertFalse(pen.render);
        assertTrue(ink.penOn());
    }

    /**
     * Elton Boox: letters written, then Eraser tapped, sometimes vanished. Two
     * strokes overlap in flight; the first stroke's pen-up used to clear the one
     * shared stroke-tool slot, and with the pen already off for a repaint the tap
     * switched the firmware to Eraser at once. The trailing pen list was then
     * read as an eraser path and deleted the letter it crossed.
     */
    @Test
    public void aTrailingPenListStaysInkWhenEraserIsTappedDuringARepaint() {
        Board page = paperPage();
        PageInkView ink = show(laidOut(page));
        settle();
        ArrayList<TouchPoint> first = points(120f, 180f);
        ArrayList<TouchPoint> second = points(122f, 182f);
        ink.rawInput().onBeginRawDrawing(false, first.get(0));
        ink.rawInput().onBeginRawDrawing(false, second.get(0));
        ink.rawInput().onPenUpRefresh(null);
        ShadowLooper.idleMainLooper();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(first));
        ink.redrawAll();
        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(second));
        settle();

        assertEquals("both letters are ink; neither list erased", 2, paper.strokes().size());
        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertFalse(pen.render);
    }

    @Test
    public void aPenStrokeAlreadyDownStaysAPenStrokeWhenEraserIsTapped() {
        Board page = paperPage();
        InkRenderer.InkStroke existing = TestStrokes.stroke(200f, 200f);
        paper.appendStroke(existing);
        PageInkView ink = laidOut(page);
        ShadowLooper.idleMainLooper();

        ArrayList<TouchPoint> path = points(200f, 200f);
        // The SDK has already queued pen-down. The eraser tap is processed first by Android,
        // then that queued pen-down. The stroke still belongs to the pen.
        new Handler(Looper.getMainLooper()).post(() -> ink.rawInput().onBeginRawDrawing(false, path.get(0)));
        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));

        assertEquals(PageInkView.Tool.ERASER, ink.tool());
        assertEquals("the pen stroke is kept and the ink under it is not erased", 2, paper.strokes().size());
        assertSame(existing, paper.strokes().get(0));
    }

    @Test
    public void anEraserStrokeAlreadyDownStaysAnEraseWhenPenIsTapped() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(200f, 200f));
        PageInkView ink = laidOut(page);
        ShadowLooper.idleMainLooper();

        ink.setTool(PageInkView.Tool.ERASER);
        ShadowLooper.idleMainLooper();
        ArrayList<TouchPoint> path = points(200f, 200f);
        ink.rawInput().onBeginRawDrawing(false, path.get(0));
        ink.setTool(PageInkView.Tool.PEN);
        ShadowLooper.idleMainLooper();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));

        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals("the stroke that started as the eraser still erases", 0, paper.strokes().size());
    }

    @Test
    public void sideButtonEraseIsNotSavedAsAPenStrokeWhenTheButtonIsAlreadyUp() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(200f, 200f));
        PageInkView ink = laidOut(page);
        ShadowLooper.idleMainLooper();

        ArrayList<TouchPoint> path = points(200f, 200f);
        // Begin reports the side button down. End can report it up before the point list arrives.
        ink.rawInput().onBeginRawDrawing(true, path.get(0));
        ink.rawInput().onEndRawDrawing(false, path.get(0));
        ink.rawInput().onRawDrawingTouchPointListReceived(list(path));

        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals("a side-button erase is not stored as a fountain stroke", 0, paper.strokes().size());
    }

    @Test
    public void aLassoStrokeAlreadyDownIsNotStoredAsAPenStroke() {
        Board page = paperPage();
        paper.appendStroke(TestStrokes.stroke(200f, 200f));
        PageInkView ink = laidOut(page);
        ShadowLooper.idleMainLooper();
        ink.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();

        ArrayList<TouchPoint> outline = new ArrayList<>();
        outline.add(new TouchPoint(150f, 150f, 0.5f, 1f, 0, 0, 1L));
        outline.add(new TouchPoint(300f, 150f, 0.5f, 1f, 0, 0, 2L));
        outline.add(new TouchPoint(300f, 300f, 0.5f, 1f, 0, 0, 3L));
        outline.add(new TouchPoint(150f, 300f, 0.5f, 1f, 0, 0, 4L));
        ink.rawInput().onBeginRawDrawing(false, outline.get(0));
        ink.setTool(PageInkView.Tool.PEN);
        ShadowLooper.idleMainLooper();
        ink.rawInput().onRawDrawingTouchPointListReceived(list(outline));

        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals("the lasso outline is not inked as a pen stroke", 1, paper.strokes().size());
    }

    @Test
    public void toolButtonsStayPressableAcrossEraserAndPen() {
        ZettelData.resetForTest();
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        ShadowLooper.idleMainLooper();

        View penButton = byDescription(root, "Pen").get(0);
        View eraserButton = byDescription(root, "Eraser").get(0);
        View lassoButton = byDescription(root, "Lasso").get(0);
        assertTrue(penButton.isEnabled());
        assertTrue(eraserButton.isEnabled());
        assertTrue(lassoButton.isEnabled());

        assertTrue(eraserButton.performClick());
        assertTrue(eraserButton.isSelected());
        assertTrue(penButton.isEnabled());
        assertTrue(eraserButton.isEnabled());
        assertTrue(lassoButton.isEnabled());

        PageInkView ink = findInk(root);
        ink.rawInput().onBeginRawDrawing(false, points(40f, 40f).get(0));
        assertTrue(penButton.performClick());
        assertTrue("pen can be selected again while a stroke is down", penButton.isSelected());
        assertFalse(eraserButton.isSelected());
        assertTrue(penButton.isEnabled());
        assertTrue(eraserButton.isEnabled());
        assertTrue(lassoButton.isEnabled());
        assertEquals(PageInkView.Tool.PEN, ink.tool());

        controller.pause().stop().destroy();
    }

    /**
     * Regression (Elton 2026-10-11): after Pen, tapping Lasso must move the
     * underline and the ink tool enum together, and TouchHelper must get DASH.
     * ToolController is the single setTool path for chrome + PageInkView.
     */
    @Test
    public void penToLassoUpdatesChromeAndToolEnumTogether() {
        ZettelData.resetForTest();
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        settle();

        View penButton = byDescription(root, "Pen").get(0);
        View lassoButton = byDescription(root, "Lasso").get(0);
        PageInkView ink = findInk(root);
        assertNotNull(ink);
        // Activity setup alone may not open the surface; arm it so style writes reach the mock pen.
        ink.onSurface(true);
        ink.dispatchWindowVisibilityChanged(View.VISIBLE);
        settle();

        assertTrue(penButton.isSelected());
        assertFalse(lassoButton.isSelected());
        assertEquals(PageInkView.Tool.PEN, ink.tool());

        assertTrue(lassoButton.performClick());
        ShadowLooper.idleMainLooper();
        settle();

        assertTrue("Lasso underline/selected affordance moves with the tool",
                lassoButton.isSelected());
        assertFalse("Pen underline clears when Lasso is selected", penButton.isSelected());
        assertEquals("ink tool enum matches chrome", PageInkView.Tool.LASSO, ink.tool());
        assertEquals("TouchHelper brush follows the same tool",
                TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        // Back to Pen, then re-tap Pen (color-menu path reasserts fountain).
        assertTrue(penButton.performClick());
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue(penButton.isSelected());
        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals(TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);

        assertTrue("re-tap Pen while already selected", penButton.performClick());
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue(penButton.isSelected());
        assertFalse(lassoButton.isSelected());
        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertEquals(TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);

        // Lasso must still move chrome + enum after the Pen color-menu path.
        assertTrue(lassoButton.performClick());
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue(lassoButton.isSelected());
        assertFalse(penButton.isSelected());
        assertEquals(PageInkView.Tool.LASSO, ink.tool());
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        controller.pause().stop().destroy();
    }

    @Test
    public void toolControllerKeepsChromeSyncedWithInkTool() {
        PageInkView ink = show(laidOut(new Board("a")));
        settle();
        final ImageButton[] buttons = new ImageButton[3];
        buttons[0] = new ImageButton(context);
        buttons[1] = new ImageButton(context);
        buttons[2] = new ImageButton(context);
        final int[] afterCalls = {0};
        ToolController tools = new ToolController(ink, new ToolController.Host() {
            @Override
            public void styleToolButton(ImageButton button, boolean selected) {
                button.setSelected(selected);
            }

            @Override
            public void onAfterToolChanged(PageInkView.Tool tool) {
                afterCalls[0]++;
                // Host must not be able to leave chrome pointing at a different tool.
                if (tool == PageInkView.Tool.LASSO) {
                    buttons[0].setSelected(true);
                    buttons[2].setSelected(false);
                }
            }
        });
        tools.bind(buttons[0], buttons[1], buttons[2], null);

        tools.setTool(PageInkView.Tool.LASSO);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(1, afterCalls[0]);
        assertEquals(PageInkView.Tool.LASSO, tools.tool());
        assertEquals(PageInkView.Tool.LASSO, ink.tool());
        assertFalse("setTool re-syncs chrome after host side effects", buttons[0].isSelected());
        assertFalse(buttons[1].isSelected());
        assertTrue(buttons[2].isSelected());
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        tools.setTool(PageInkView.Tool.PEN);
        ShadowLooper.idleMainLooper();
        settle();
        assertEquals(PageInkView.Tool.PEN, tools.tool());
        assertEquals(PageInkView.Tool.PEN, ink.tool());
        assertTrue(buttons[0].isSelected());
        assertFalse(buttons[2].isSelected());
        assertEquals(TouchHelper.STROKE_STYLE_FOUNTAIN, pen.strokeStyle);
    }

    /**
     * Regression (Elton 2026-10-12): after a lasso move the tool stays LASSO
     * (chrome + enum + DASH), matching Boox Notes — not an auto-switch to Pen.
     */
    @Test
    public void afterLassoMoveToolRemainsLassoInActivity() {
        ZettelData.resetForTest();
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        Board page = repo.scratchpadPages().isEmpty()
                ? repo.createPage(null)
                : repo.scratchpadPages().get(0);
        com.zetteldraw.penpoc.data.TestInk.ensureSlice(page);
        page.paper().appendStroke(TestStrokes.stroke(200f, page.paperOrigin() + 200f));
        repo.saveInk(page);
        BoardRepository.NotebookInfo notebook = repo.createNotebook("stay-lasso");
        assertTrue(repo.ensureSheet(notebook.id(), 800));
        repo.movePageToNotebook(page.id, notebook.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        settle();
        NavClicks.openNotebook(root, "stay-lasso");
        settle();

        View penButton = byDescription(root, "Pen").get(0);
        View lassoButton = byDescription(root, "Lasso").get(0);
        PageInkView ink = findInk(root);
        assertNotNull(ink);
        ink.onSurface(true);
        ink.dispatchWindowVisibilityChanged(View.VISIBLE);
        settle();

        assertTrue(lassoButton.performClick());
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue(lassoButton.isSelected());
        assertFalse(penButton.isSelected());
        assertEquals(PageInkView.Tool.LASSO, ink.tool());

        ink.finishLasso(outlineAround(200f, 200f));
        ShadowLooper.idleMainLooper();
        settle();
        assertTrue(ink.hasSelection());

        touch(ink, MotionEvent.ACTION_DOWN, 210f, 205f);
        touch(ink, MotionEvent.ACTION_MOVE, 260f, 235f);
        touch(ink, MotionEvent.ACTION_UP, 310f, 285f);
        settle();

        assertTrue("selection stays after move", ink.hasSelection());
        assertEquals(PageInkView.Tool.LASSO, ink.tool());
        assertTrue("underline stays on Lasso after move", lassoButton.isSelected());
        assertFalse(penButton.isSelected());
        assertEquals(TouchHelper.STROKE_STYLE_DASH, pen.strokeStyle);

        controller.pause().stop().destroy();
    }

    /** Live Onyx ink and the committed stroke both follow the one pen width. */
    @Test
    public void penWidthDrivesLiveInkAndCommittedStrokeAlike() {
        Board page = paperPage();
        PageInkView ink = show(laidOut(page));
        settle();
        assertEquals(InkRenderer.BASE_WIDTH_PX * ink.inkScale(), pen.width, 1e-4f);
        ink.rawInput().onRawDrawingTouchPointListReceived(list(points(100f, 100f)));
        settle();
        int thickest = PenWidth.MM.length - 1;
        ink.setPenWidth(PenWidth.px(thickest));
        settle();
        assertEquals(PenWidth.px(thickest) * ink.inkScale(), pen.width, 1e-4f);
        ink.rawInput().onRawDrawingTouchPointListReceived(list(points(100f, 300f)));
        settle();
        float ratio = PenWidth.MM[thickest] / 0.5f;
        assertEquals(paper.strokes().get(0).maxWidth * ratio, paper.strokes().get(1).maxWidth, 1e-3f);
    }

    /** Re-tapping Pen opens the width popover with ink paused; releasing on a tick saves it and closes. */
    @Test
    public void penRetapPicksAWidthThatPersists() {
        ZettelData.resetForTest();
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        settle();
        PageInkView ink = findInk(root);
        ink.onSurface(true);
        ink.dispatchWindowVisibilityChanged(View.VISIBLE);
        settle();
        View penButton = byDescription(root, "Pen").get(0);
        assertTrue(penButton.performClick());
        settle();
        android.widget.SeekBar bar = (android.widget.SeekBar) byDescription(root, "Pen width 0.5 mm").get(0);
        assertFalse("pen is paused under the popover", ink.inkEnabled());
        int thickest = PenWidth.MM.length - 1;
        bar.setProgress(thickest);
        org.robolectric.Shadows.shadowOf(bar).getOnSeekBarChangeListener().onStopTrackingTouch(bar);
        settle();
        assertTrue("popover closed and pen resumed", byDescription(root, "Pen width 3.0 mm").isEmpty());
        assertEquals(thickest, PenWidth.load(context));
        assertEquals(PenWidth.px(thickest) * ink.inkScale(), pen.width, 1e-4f);
        controller.pause().stop().destroy();
    }

    private Board paperPage() {
        if (paper.indexOfSliceId("a") < 0) {
            paper.appendBlankPage("a");
        }
        Board page = new Board("a");
        page.seat(null, paper);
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

    private static ArrayList<TouchPoint> outlineAround(float x, float y) {
        ArrayList<TouchPoint> outline = new ArrayList<>();
        outline.add(new TouchPoint(x - 40f, y - 40f, 0.5f, 1f, 0, 0, 1L));
        outline.add(new TouchPoint(x + 40f, y - 40f, 0.5f, 1f, 0, 0, 2L));
        outline.add(new TouchPoint(x + 40f, y + 40f, 0.5f, 1f, 0, 0, 3L));
        outline.add(new TouchPoint(x - 40f, y + 40f, 0.5f, 1f, 0, 0, 4L));
        return outline;
    }

    private static void touch(View target, int action, float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
        target.dispatchTouchEvent(event);
        event.recycle();
    }

    private static TouchPointList list(List<TouchPoint> points) {
        TouchPointList list = new TouchPointList();
        for (TouchPoint point : points) {
            list.add(point);
        }
        return list;
    }

    private static List<View> byDescription(View view, String description) {
        List<View> out = new ArrayList<>();
        collect(view, description, out);
        return out;
    }

    private static void collect(View view, String description, List<View> out) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (description.contentEquals(String.valueOf(view.getContentDescription()))) {
            out.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collect(group.getChildAt(i), description, out);
            }
        }
    }

    private static TextView findText(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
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

    /**
     * Models the Boox: {@code setRawDrawingEnabled(true)} turns brush and render
     * back on, the way {@code resetPenDefaultRawDrawing} does.
     */
    private static final class Pen implements SurfaceWorker.RawPen {
        boolean raw;
        boolean brush;
        boolean render;
        int strokeStyle = -1;
        float width;
        int strokeColor = 0;
        private int seq;
        /** Sequence number of the last {@code setRawDrawingEnabled(true)}, or -1. */
        int lastEnable = -1;
        /** Sequence number of the last style write, or -1. */
        int lastStyle = -1;
        /** Sequence number of the last style write with brush and render off, or -1. */
        int lastOffSwitches = -1;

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
            strokeStyle = next.strokeStyle;
            width = next.width;
            strokeColor = next.color;
            brush = next.brush;
            render = next.render;
            seq++;
            lastStyle = seq;
            if (!next.brush && !next.render) {
                lastOffSwitches = seq;
            }
        }

        @Override
        public void setRawDrawingEnabled(boolean enabled) {
            raw = enabled;
            seq++;
            if (enabled) {
                brush = true;
                render = true;
                lastEnable = seq;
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
