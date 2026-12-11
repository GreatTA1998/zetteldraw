package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.sync.PrepareOutcome;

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

/** Settings status line shows the last Prepare outcome across reopen. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class PrepareOutcomeSettingsTest {
    @Before
    public void fresh() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        var app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, 0).edit().clear().commit();
        PrepareOutcome.clear(app);
    }

    @Test
    public void settingsShowsPersistedReadyLine() throws Exception {
        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        CanvasActivity activity = c.get();
        long gen = ZettelData.repository(activity).maxOutboxQueuedAt();
        PrepareOutcome.markSuccess(activity, System.currentTimeMillis(), gen);

        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(activity);
        ShadowLooper.idleMainLooper();

        View overlay = (View) field(activity, "overlay");
        TextView status = findVisibleStatus(overlay);
        assertNotNull(status);
        String text = status.getText().toString();
        assertTrue(text, text.toLowerCase().contains("ready to hand off"));
        assertTrue(text, text.toLowerCase().contains("synced"));

        Method dismiss = CanvasActivity.class.getDeclaredMethod("dismissOverlay");
        dismiss.setAccessible(true);
        dismiss.invoke(activity);
        ShadowLooper.idleMainLooper();
        show.invoke(activity);
        ShadowLooper.idleMainLooper();
        overlay = (View) field(activity, "overlay");
        status = findVisibleStatus(overlay);
        assertNotNull(status);
        assertTrue(status.getText().toString().toLowerCase().contains("ready to hand off"));
        c.pause().stop().destroy();
    }

    @Test
    public void settingsShowsPersistedFailureReason() throws Exception {
        var app = ApplicationProvider.getApplicationContext();
        PrepareOutcome.markFailure(app, System.currentTimeMillis(),
                "Couldn't reach the server. Try again.");

        ActivityController<CanvasActivity> c = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        Method show = CanvasActivity.class.getDeclaredMethod("showSettings");
        show.setAccessible(true);
        show.invoke(c.get());
        ShadowLooper.idleMainLooper();

        TextView status = findVisibleStatus((View) field(c.get(), "overlay"));
        assertNotNull(status);
        assertEquals("Couldn't reach the server. Try again.", status.getText().toString());
        c.pause().stop().destroy();
    }

    private static TextView findVisibleStatus(View view) {
        if (view instanceof TextView
                && view.getVisibility() == View.VISIBLE
                && !(view instanceof Button)
                && !(view instanceof CheckBox)) {
            TextView tv = (TextView) view;
            CharSequence t = tv.getText();
            if (t != null && (t.toString().toLowerCase().contains("ready to hand off")
                    || t.toString().toLowerCase().contains("couldn't"))) {
                return tv;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView found = findVisibleStatus(g.getChildAt(i));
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
