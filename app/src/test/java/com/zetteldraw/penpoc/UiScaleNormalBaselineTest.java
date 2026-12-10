package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.HorizontalScrollView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.BoardRepository;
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

/**
 * Normal must match the pre-UiScale (#65 / v236) chrome: identity Configuration
 * wrap and the classic top-bar sibling structure (no tool HSV). Golden px use
 * system density — the same numbers a pre-#65 build produced on these widths.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = IdleSurfaceViewShadow.class)
public class UiScaleNormalBaselineTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        assertFalse(UiScale.bold(app));
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        BoardRepository.NotebookInfo book = repo.createNotebook("Zetteldraw");
        repo.ensureSheet(book.id(), 800);
        if (repo.pages(book.id()).isEmpty()) {
            repo.createPage(book.id());
        }
    }

    @Test
    @Config(qualifiers = "w632dp-h840dp-xhdpi")
    public void go7NormalMatchesPreScaleChrome() throws Exception {
        assertNormalBaseline(1264);
    }

    @Test
    @Config(qualifiers = "w930dp-h1240dp-xhdpi")
    public void air6cWidthNormalMatchesPreScaleChrome() throws Exception {
        assertNormalBaseline(1860);
    }

    private static void assertNormalBaseline(int expectedRootW) throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        assertEquals(UiScale.Size.NORMAL, UiScale.load(app));
        assertFalse(UiScale.bold(app));
        assertSame(app, UiScale.wrap(app));

        DisplayMetrics sys = Resources.getSystem().getDisplayMetrics();
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View root = activity.getWindow().getDecorView();
        assertEquals(expectedRootW, root.getWidth());

        DisplayMetrics act = activity.getResources().getDisplayMetrics();
        assertEquals("Normal density matches system (no wrap nudge)",
                sys.densityDpi, act.densityDpi);
        assertEquals(sys.density, act.density, 0.001f);
        assertEquals(1f, activity.getResources().getConfiguration().fontScale
                / Resources.getSystem().getConfiguration().fontScale, 0.001f);

        View scratch = (View) field(activity, "scratchpadTab");
        View lasso = (View) field(activity, "lassoButton");
        View pen = (View) field(activity, "penButton");
        View settings = (View) field(activity, "settingsButton");
        Button chip = (Button) field(activity, "activeNotebookButton");
        View topBar = (View) field(activity, "topBar");

        // Classic pre-#65 structure: tools are direct siblings of Scratchpad.
        assertSame("Normal top bar: Lasso sibling of Scratchpad",
                scratch.getParent(), lasso.getParent());
        assertSame(scratch.getParent(), settings.getParent());
        assertSame(scratch.getParent(), topBar);
        assertNull("Normal has no tool HorizontalScrollView", ancestorScroll(lasso));

        int icon = Math.round(48 * sys.density);
        assertEquals("icon 48dp @ system density", icon, pen.getWidth());
        assertEquals(icon, pen.getHeight());
        assertEquals(icon, lasso.getWidth());
        assertEquals(icon, settings.getWidth());
        assertEquals(Math.round(220 * sys.density), chip.getMaxWidth());
        assertTrue("top bar at least icon-tall", topBar.getHeight() >= icon);
        assertTrue("chip at least 48dp tall", chip.getHeight() >= icon);

        View create = (View) field(activity, "createPageButton");
        assertTrue(create.getWidth() <= root.getWidth());
        assertTrue(create.getHeight() > 0);

        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(activity);
        ShadowLooper.idleMainLooper();
        View overlay = (View) field(activity, "overlay");
        overlay.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
        assertTrue(overlay.getMeasuredWidth() <= root.getWidth());
        assertTrue(overlay.getMeasuredHeight() <= root.getHeight());

        c.pause().stop().destroy();
    }

    private static HorizontalScrollView ancestorScroll(View view) {
        for (ViewParent p = view.getParent(); p != null; p = p.getParent()) {
            if (p instanceof HorizontalScrollView) {
                return (HorizontalScrollView) p;
            }
        }
        return null;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
