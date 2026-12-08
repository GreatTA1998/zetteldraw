package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class UiScaleTest {
    private Context app;

    @Before
    public void resetPrefs() {
        app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void defaultsToNormalAndPersistsCycle() {
        assertEquals(UiScale.Size.NORMAL, UiScale.load(app));
        assertEquals(1f, UiScale.factor(app), 0f);

        assertTrue(UiScale.save(app, UiScale.Size.LARGE));
        assertEquals(UiScale.Size.LARGE, UiScale.load(app));
        assertEquals(1.25f, UiScale.factor(UiScale.Size.LARGE), 0f);
        assertFalse(UiScale.save(app, UiScale.Size.LARGE));

        assertTrue(UiScale.save(app, UiScale.Size.LARGER));
        assertEquals(1.5f, UiScale.factor(app), 0f);
        assertEquals(UiScale.Size.NORMAL, UiScale.Size.LARGER.next());
    }

    @Test
    public void wrapScalesDensityAndFontTogether() {
        UiScale.save(app, UiScale.Size.LARGE);
        int baseDpi = app.getResources().getDisplayMetrics().densityDpi;
        float baseFont = app.getResources().getConfiguration().fontScale;

        Context chrome = UiScale.wrap(app);
        Configuration cfg = chrome.getResources().getConfiguration();
        assertEquals(Math.round(baseDpi * 1.25f), cfg.densityDpi);
        assertEquals(baseFont * 1.25f, cfg.fontScale, 0.001f);

        assertEquals("normal is a no-op wrap", app, UiScale.wrap(
                // fresh prefs cleared then NORMAL
                resetToNormal()));
    }

    private Context resetToNormal() {
        app.getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        return app;
    }
}
