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
 * A notebook lives in page space: a screen wider than the page shows it centred
 * at its own size, a narrower one shrinks it to fit, and no screen size reaches
 * the notebook file.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = IdleSurfaceViewShadow.class)
public class PageSpaceTest {
    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
    }

    /** Boox Note Air 6C in portrait: 1860 px across, the same 300 PPI as the Go 7. */
    @Test
    @Config(qualifiers = "w1860dp-h2480dp")
    public void aWiderScreenCentresThePageAtItsOwnSize() throws Exception {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View area = (View) field(controller.get(), "drawingArea");
        PageInkView ink = (PageInkView) field(controller.get(), "inkView");
        Board page = firstPage(controller.get().getWindow().getDecorView());

        assertEquals(NotebookPaper.PAGE_WIDTH, area.getWidth());
        assertEquals("centred", (1860 - NotebookPaper.PAGE_WIDTH) / 2, area.getLeft());
        assertEquals("sliced in page space, not at this screen's height", NotebookPaper.NEW_SLICE_HEIGHT,
                page.slicePx);
        ink.addStroke(points(100f, 200f));
        TouchPoint stored = page.paper.strokes().get(0).points.get(0);
        assertEquals("imprinted as-is", 100f, stored.x, 0f);
        assertEquals(200f, stored.y, 0f);
        controller.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w632dp-h1000dp")
    public void aNarrowerScreenShrinksThePageWithoutDistortingIt() throws Exception {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        PageInkView ink = (PageInkView) field(controller.get(), "inkView");
        Board page = firstPage(root);

        View slot = (View) CanvasActivitySmokeTest.pageLabelViews(root).get(0).getParent();
        assertEquals("the page chrome shrinks with the ink", Math.round(NotebookPaper.NEW_SLICE_HEIGHT * 0.5f),
                slot.getLayoutParams().height);
        ink.addStroke(points(100f, 200f));
        List<TouchPoint> stored = page.paper.strokes().get(0).points;
        assertEquals(200f, stored.get(0).x, 0f);
        assertEquals(400f, stored.get(0).y, 0f);
        assertEquals("x and y scale alike", 1.5f,
                (stored.get(5).x - stored.get(0).x) / (stored.get(5).y - stored.get(0).y), 1e-4f);
        controller.pause().stop().destroy();
    }

    /** The first page the Create control adds to the Scratchpad the app just made. */
    private static Board firstPage(View root) {
        ShadowLooper.idleMainLooper();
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
}
