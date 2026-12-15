package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;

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
import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * Chrome UiScale must not move page-space ink, pageWidth, or viewport scale.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = IdleSurfaceViewShadow.class)
public class UiScaleInkIndependenceTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    @Config(qualifiers = "w1264dp-h2000dp")
    public void strokeCoordsAndPageWidthIgnoreUiScale() throws Exception {
        Sample normal = sample(UiScale.Size.NORMAL);
        Sample larger = sample(UiScale.Size.LARGER);

        assertEquals(normal.pageWidth, larger.pageWidth);
        assertEquals(normal.areaWidth, larger.areaWidth);
        assertEquals(normal.scale, larger.scale, 0f);
        assertEquals(normal.x, larger.x, 0f);
        assertEquals(normal.y, larger.y, 0f);
        assertEquals("page gap stays on system density", normal.pageGap, larger.pageGap);
    }

    @Test
    @Config(qualifiers = "w1860dp-h2480dp")
    public void air6cChromeAtLargerStillLeavesDrawingWidth() throws Exception {
        UiScale.save(ApplicationProvider.getApplicationContext(), UiScale.Size.LARGER);
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View area = (View) field(c.get(), "drawingArea");
        assertEquals(1860, area.getWidth());
        c.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w1264dp-h2000dp")
    public void go7SettingsAndCreateBlockFitAtLarger() throws Exception {
        UiScale.save(ApplicationProvider.getApplicationContext(), UiScale.Size.LARGER);
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View root = activity.getWindow().getDecorView();
        int rootW = Math.max(1, root.getWidth());
        int rootH = Math.max(1, root.getHeight());

        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(activity);
        ShadowLooper.idleMainLooper();
        View overlay = (View) field(activity, "overlay");
        overlay.measure(
                View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST));
        assertTrue("settings fits Go 7 width", overlay.getMeasuredWidth() <= rootW);
        assertTrue("settings fits Go 7 height", overlay.getMeasuredHeight() <= rootH);

        View create = (View) field(activity, "createPageButton");
        create.measure(
                View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        assertTrue(create.getMeasuredWidth() <= rootW);
        assertTrue(create.getMeasuredHeight() > 0);
        c.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w632dp-h840dp-xhdpi")
    public void settingsSeekBarAndBoldTextSaveTheChoice() throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(c.get());
        ShadowLooper.idleMainLooper();
        View root = c.get().getWindow().getDecorView();
        SeekBar bar = seekBar(root);
        assertTrue("UI size SeekBar", bar != null);
        bar.setProgress(UiScale.Size.LARGEST.ordinal());
        // Release applies (drag does not recreate continuously).
        Field listener = SeekBar.class.getDeclaredField("mOnSeekBarChangeListener");
        listener.setAccessible(true);
        ((SeekBar.OnSeekBarChangeListener) listener.get(bar)).onStopTrackingTouch(bar);
        ShadowLooper.idleMainLooper();
        // Recreate reopens settings; toggle Bold on the new activity.
        ActivityController<CanvasActivity> c2 = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        show.invoke(c2.get());
        ShadowLooper.idleMainLooper();
        View bold = text(c2.get().getWindow().getDecorView(), "Bold text");
        assertTrue(bold != null);
        bold.performClick();
        ShadowLooper.idleMainLooper();
        c2.get().finish();
        c.get().finish();
        assertEquals(UiScale.Size.LARGEST, UiScale.load(app));
        assertTrue(UiScale.bold(app));
    }

    private static SeekBar seekBar(View view) {
        if (view instanceof SeekBar) {
            return (SeekBar) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                SeekBar found = seekBar(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static View text(View view, String text) {
        if (view instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) view).getText())) {
            return view;
        }
        for (int i = 0; view instanceof android.view.ViewGroup && i < ((android.view.ViewGroup) view).getChildCount(); i++) {
            View found = text(((android.view.ViewGroup) view).getChildAt(i), text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Sample sample(UiScale.Size size) throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        ZettelData.resetForTest();
        var repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, NotebookPaper.PAGE_WIDTH, 1521));
        repo.createPage(null);
        UiScale.save(app, size);

        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View area = (View) field(activity, "drawingArea");
        PageInkView ink = (PageInkView) field(activity, "inkView");
        Board page = ZettelData.repository(app).scratchpadPages().get(0);
        ink.addStroke(points(100f, 200f));
        TouchPoint stored = page.paper().strokes().get(0).points.get(0);
        Sample s = new Sample(
                page.paper().pageWidth,
                area.getWidth(),
                InkViewport.scaleFor(area.getWidth(), page.paper().pageWidth),
                stored.x,
                stored.y,
                (Integer) field(activity, "pageGap"));
        c.pause().stop().destroy();
        return s;
    }

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private record Sample(int pageWidth, int areaWidth, float scale, float x, float y, int pageGap) {
    }
}
