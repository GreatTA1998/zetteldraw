package com.zetteldraw.penpoc;

import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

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
 * Settings must grow with Prepare-transfer / Compact status instead of locking
 * a fixed height at open and forcing early scroll.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class SettingsPanelGrowTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        ApplicationProvider.getApplicationContext()
                .getSharedPreferences(UiScale.PREFS, 0).edit().clear().commit();
    }

    @Test
    public void settingsGrowsWhenStatusAppearsAndStaysOnScreen() throws Exception {
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        View root = activity.getWindow().getDecorView();
        int rootH = root.getHeight();

        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(activity);
        ShadowLooper.idleMainLooper();

        View overlay = (View) field(activity, "overlay");
        ScrollView scroll = findScroll(overlay);
        assertTrue("settings ScrollView", scroll != null);
        int before = scroll.getHeight();

        TextView status = findGoneText(scroll);
        assertTrue("status line starts gone", status != null);
        status.setVisibility(View.VISIBLE);
        status.setText("Preparing transfer — syncing until caught up…\n"
                + "Backup complete. Ready to hand off on the web.");
        scroll.requestLayout();
        overlay.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(rootH, View.MeasureSpec.EXACTLY));
        overlay.layout(0, 0, overlay.getMeasuredWidth(), overlay.getMeasuredHeight());
        ShadowLooper.idleMainLooper();

        int after = scroll.getHeight();
        int maxH = Math.max(dp(activity, 240), Math.round(rootH * 0.78f));
        assertTrue("status should grow panel (before=" + before + " after=" + after + ")",
                after > before);
        assertTrue("panel stays within screen cap (after=" + after + " maxH=" + maxH + ")",
                after <= maxH);
        assertTrue("panel stays on screen (after=" + after + " rootH=" + rootH + ")",
                after <= rootH);
        c.pause().stop().destroy();
    }

    private static int dp(CanvasActivity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private static ScrollView findScroll(View view) {
        if (view instanceof ScrollView) {
            return (ScrollView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                ScrollView found = findScroll(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static TextView findGoneText(View view) {
        if (view instanceof TextView && view.getVisibility() == View.GONE
                && !(view instanceof android.widget.Button)
                && !(view instanceof android.widget.CheckBox)) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView found = findGoneText(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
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
