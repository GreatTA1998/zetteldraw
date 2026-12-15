package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;

import android.app.Application;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.ZettelData;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Daily UX: a new notebook fills the creating device. Transfer: a narrower
 * screen shrinks by width; a wider one centers a legacy Go 7 page.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = IdleSurfaceViewShadow.class)
public class PageSpaceTest {
    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
    }

    /** Note Air 6C portrait: fresh notebook fills the drawing area. */
    @Test
    @Config(qualifiers = "w1860dp-h2480dp")
    public void aNewNotebookFillsTheCreatingDevice() throws Exception {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View area = (View) field(controller.get(), "drawingArea");
        PageInkView ink = (PageInkView) field(controller.get(), "inkView");
        Board page = firstPage(controller.get().getWindow().getDecorView());

        assertEquals("daily UX: page is the drawing area", 1860, area.getWidth());
        assertEquals(0, area.getLeft());
        assertEquals("slice height follows this device's drawing area", page.slicePx(),
                page.paper().sliceHeight);
        assertEquals(1860, page.paper().pageWidth);
        ink.addStroke(points(100f, 200f));
        TouchPoint stored = page.paper().strokes().get(0).points.get(0);
        assertEquals("imprinted as-is", 100f, stored.x, 0f);
        assertEquals(200f, stored.y, 0f);
        controller.pause().stop().destroy();
    }

    /** Legacy Go 7 sheet on Air 6C: centered, never stretched. */
    @Test
    @Config(qualifiers = "w1860dp-h2480dp")
    public void aLegacyGo7PageIsCentredOnAWiderScreen() throws Exception {
        var repo = ZettelData.repository(ApplicationProvider.getApplicationContext());
        assertTrue(repo.ensureSheet(null, NotebookPaper.PAGE_WIDTH, 1521));
        repo.createPage(null);
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View area = (View) field(controller.get(), "drawingArea");
        Board page = ZettelData.repository(ApplicationProvider.getApplicationContext())
                .scratchpadPages().get(0);

        assertEquals(NotebookPaper.PAGE_WIDTH, page.paper().pageWidth);
        assertEquals(NotebookPaper.PAGE_WIDTH, area.getWidth());
        assertEquals("centred", (1860 - NotebookPaper.PAGE_WIDTH) / 2, area.getLeft());
        controller.pause().stop().destroy();
    }

    /** Go 7 page (1264) on a half-width surface: shrink by width only. */
    @Test
    @Config(qualifiers = "w632dp-h1000dp")
    public void aNarrowerScreenShrinksThePageWithoutDistortingIt() throws Exception {
        var repo = ZettelData.repository(ApplicationProvider.getApplicationContext());
        assertTrue(repo.ensureSheet(null, NotebookPaper.PAGE_WIDTH, 1521));
        repo.createPage(null);
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View root = controller.get().getWindow().getDecorView();
        PageInkView ink = (PageInkView) field(controller.get(), "inkView");
        Board page = ZettelData.repository(ApplicationProvider.getApplicationContext())
                .scratchpadPages().get(0);

        View slot = (View) CanvasActivitySmokeTest.pageLabelViews(root).get(0).getParent().getParent().getParent();
        assertEquals("the page chrome shrinks with the ink",
                Math.round(1521 * 0.5f), slot.getLayoutParams().height);
        ink.addStroke(points(100f, 200f));
        List<TouchPoint> stored = page.paper().strokes().get(0).points;
        assertEquals(200f, stored.get(0).x, 0f);
        assertEquals(400f, stored.get(0).y, 0f);
        assertEquals("x and y scale alike", 1.5f,
                (stored.get(5).x - stored.get(0).x) / (stored.get(5).y - stored.get(0).y), 1e-4f);
        controller.pause().stop().destroy();
    }

    private static Board firstPage(View root) {
        ShadowLooper.idleMainLooper();
        // Scratchpad cold-open already seeds one Create (+) page — use it.
        // Do not click + here: that appends another page and bounded-scrolls.
        List<Board> pages = ZettelData.repository(ApplicationProvider.getApplicationContext())
                .scratchpadPages();
        if (!pages.isEmpty()) {
            return pages.get(0);
        }
        ArrayList<View> create = new ArrayList<>();
        root.findViewsWithText(create, "Create new page", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        create.get(0).performClick();
        ShadowLooper.idleMainLooper();
        return ZettelData.repository(ApplicationProvider.getApplicationContext()).scratchpadPages().get(0);
    }

    private static Object field(CanvasActivity activity, String name) throws Exception {
        Field field = CanvasActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(activity);
    }

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static void assertTrue(boolean value) {
        org.junit.Assert.assertTrue(value);
    }
}
