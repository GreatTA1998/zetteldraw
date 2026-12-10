package com.zetteldraw.penpoc;

import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.SeekBar;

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
 * Every UiScale on Go 7 width: tool strip reachable; Settings, snackbar, and
 * notebook menu measure within the screen (no clip-off).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class UiScaleChromeFitTest {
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
    public void chromeFitsAndToolsReachableAtEverySize() throws Exception {
        for (UiScale.Size size : UiScale.Size.values()) {
            assertFit(size, false);
        }
        // Largest + bold: densest chrome still fits Go 7.
        assertFit(UiScale.Size.LARGEST, true);
    }

    private static void assertFit(UiScale.Size size, boolean bold) throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        UiScale.save(app, size);
        UiScale.saveBold(app, bold);
        String label = size.key + (bold ? "+bold" : "");

        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View root = activity.getWindow().getDecorView();
        int rootW = root.getWidth();
        int rootH = root.getHeight();
        NavClicks.openNotebook(root, "Zetteldraw");
        ShadowLooper.idleMainLooper();
        relayout(root);

        View[] strip = {
                (View) field(activity, "undoButton"),
                (View) field(activity, "redoButton"),
                (View) field(activity, "penButton"),
                (View) field(activity, "eraserButton"),
                (View) field(activity, "lassoButton"),
                (View) field(activity, "settingsButton"),
        };
        for (View tool : strip) {
            assertTrue(label + " " + tool.getContentDescription() + " reachable",
                    bringFullyOnScreen(tool));
        }

        Method showSettings = CanvasActivity.class.getDeclaredMethod("showSettings");
        showSettings.setAccessible(true);
        showSettings.invoke(activity);
        ShadowLooper.idleMainLooper();
        View overlay = (View) field(activity, "overlay");
        assertFits(label + " settings", overlay, rootW, rootH);
        SeekBar sizeBar = findSeekBar(overlay);
        assertTrue(label + " settings SeekBar present", sizeBar != null);
        assertTrue(label + " SeekBar ticks == sizes",
                sizeBar.getMax() == UiScale.Size.values().length - 1);
        assertTrue(label + " SeekBar at " + size.key,
                sizeBar.getProgress() == size.ordinal());

        Method dismiss = CanvasActivity.class.getDeclaredMethod("dismissOverlay");
        dismiss.setAccessible(true);
        dismiss.invoke(activity);
        ShadowLooper.idleMainLooper();

        Method showFeedback = CanvasActivity.class.getDeclaredMethod("showFeedback", String.class);
        showFeedback.setAccessible(true);
        showFeedback.invoke(activity, "couldn’t share that page");
        ShadowLooper.idleMainLooper();
        View chip = (View) field(activity, "deleteUndoBar");
        assertTrue(label + " feedback chip visible", chip.getVisibility() == View.VISIBLE);
        assertFits(label + " feedback chip", chip, rootW, rootH);

        Method showSwitcher = CanvasActivity.class.getDeclaredMethod("showNotebookSwitcher");
        showSwitcher.setAccessible(true);
        showSwitcher.invoke(activity);
        ShadowLooper.idleMainLooper();
        overlay = (View) field(activity, "overlay");
        assertFits(label + " notebook menu", overlay, rootW, rootH);

        c.pause().stop().destroy();
    }

    private static SeekBar findSeekBar(View view) {
        if (view instanceof SeekBar) {
            return (SeekBar) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                SeekBar found = findSeekBar(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void assertFits(String label, View view, int rootW, int rootH) {
        view.measure(
                View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.AT_MOST));
        assertTrue(label + " width " + view.getMeasuredWidth() + " > " + rootW,
                view.getMeasuredWidth() <= rootW);
        assertTrue(label + " height " + view.getMeasuredHeight() + " > " + rootH,
                view.getMeasuredHeight() <= rootH);
    }

    private static void relayout(View root) {
        root.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
    }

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
            relayout(tool.getRootView());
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
