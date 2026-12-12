package com.zetteldraw.penpoc;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;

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

/** Prepare progress dialog ignores outside taps and keeps an explicit Cancel. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class PrepareDialogTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
    }

    @Test
    public void scrimTapDoesNotDismissPrepareDialog() throws Exception {
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        Method show = CanvasActivity.class.getDeclaredMethod("showPrepareDialog");
        show.setAccessible(true);
        show.invoke(activity);
        ShadowLooper.idleMainLooper();

        View overlay = (View) field(activity, "overlay");
        assertNotNull(overlay);
        overlay.performClick();
        ShadowLooper.idleMainLooper();
        assertNotNull("scrim tap must not close Prepare", field(activity, "overlay"));

        Method dismiss = CanvasActivity.class.getDeclaredMethod("dismissOverlay");
        dismiss.setAccessible(true);
        dismiss.invoke(activity);
        assertNotNull("dismissOverlay must not close Prepare", field(activity, "overlay"));

        Button cancel = findButton((View) field(activity, "overlay"), "Cancel");
        assertNotNull(cancel);
        TextView line = (TextView) field(activity, "prepareDialogLine");
        assertTrue(line.getText().toString().contains("Preparing"));
        c.pause().stop().destroy();
    }

    private static Button findButton(View root, String label) {
        if (root instanceof Button && label.contentEquals(((Button) root).getText())) {
            return (Button) root;
        }
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = findButton(group.getChildAt(i), label);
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
