package com.zetteldraw.penpoc;

import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewParent;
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

/**
 * Go 7 (~632dp × xhdpi → 1264px). At Large/Larger the chrome density grows but
 * the pixel width does not — Lasso and settings must stay reachable (chip
 * shrinks; tool strip scrolls).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class UiScaleTopBarFitTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo book = repo.createNotebook("Zetteldraw");
        repo.ensureSheet(book.id(), 800);
        if (repo.pages(book.id()).isEmpty()) {
            repo.createPage(book.id());
        }
    }

    @Test
    public void fullToolStripReachableAtEveryUiScale() throws Exception {
        for (UiScale.Size size : UiScale.Size.values()) {
            assertStripReachable(size);
        }
    }

    private static void assertStripReachable(UiScale.Size size) throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        UiScale.save(app, size);

        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View root = activity.getWindow().getDecorView();
        NavClicks.openNotebook(root, "Zetteldraw");
        ShadowLooper.idleMainLooper();
        root.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());

        View[] strip = {
                (View) field(activity, "undoButton"),
                (View) field(activity, "redoButton"),
                (View) field(activity, "penButton"),
                (View) field(activity, "eraserButton"),
                (View) field(activity, "lassoButton"),
                (View) field(activity, "settingsButton"),
        };
        for (View tool : strip) {
            assertTrue(size.key + " tool laid out", tool.getWidth() > 0 && tool.getHeight() > 0);
            assertTrue(size.key + " " + tool.getContentDescription() + " reachable",
                    bringFullyOnScreen(tool));
        }
        c.pause().stop().destroy();
    }

    /** Scroll ancestor HSV if needed so the tool's full bounds are on screen. */
    private static boolean bringFullyOnScreen(View tool) {
        HorizontalScrollView scroll = ancestorScroll(tool);
        if (scroll != null) {
            int[] toolLoc = new int[2];
            int[] scrollLoc = new int[2];
            tool.getLocationOnScreen(toolLoc);
            scroll.getLocationOnScreen(scrollLoc);
            int leftPad = toolLoc[0] - scrollLoc[0];
            int rightPad = leftPad + tool.getWidth() - scroll.getWidth();
            if (leftPad < 0) {
                scroll.scrollBy(leftPad, 0);
            } else if (rightPad > 0) {
                scroll.scrollBy(rightPad, 0);
            }
            scroll.forceLayout();
            View root = tool.getRootView();
            root.measure(
                    View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
            root.layout(0, 0, root.getWidth(), root.getHeight());
        }
        Rect visible = new Rect();
        if (!tool.getGlobalVisibleRect(visible)) {
            return false;
        }
        return visible.width() >= tool.getWidth() && visible.height() >= tool.getHeight();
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
