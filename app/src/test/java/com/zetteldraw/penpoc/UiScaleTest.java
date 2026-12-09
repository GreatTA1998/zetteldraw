package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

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
    public void defaultsToNormalAndPersistsChoice() {
        assertEquals(UiScale.Size.NORMAL, UiScale.load(app));
        assertEquals(1f, UiScale.fontFactor(UiScale.Size.NORMAL), 0f);
        assertEquals(1f, UiScale.densityFactor(UiScale.Size.NORMAL), 0f);

        assertTrue(UiScale.save(app, UiScale.Size.LARGE));
        assertEquals(UiScale.Size.LARGE, UiScale.load(app));
        assertEquals(1.18f, UiScale.fontFactor(UiScale.Size.LARGE), 0f);
        assertEquals(1.04f, UiScale.densityFactor(UiScale.Size.LARGE), 0f);
        assertFalse(UiScale.save(app, UiScale.Size.LARGE));

        assertTrue(UiScale.save(app, UiScale.Size.LARGER));
        assertEquals(1.32f, UiScale.fontFactor(UiScale.load(app)), 0f);
        assertEquals(1.08f, UiScale.densityFactor(UiScale.Size.LARGER), 0f);
    }

    @Test
    public void normalWrapIsIdentity() {
        assertSame(app, UiScale.wrap(app));
        Configuration base = app.getResources().getConfiguration();
        Configuration wrapped = UiScale.wrap(app).getResources().getConfiguration();
        assertEquals(base.fontScale, wrapped.fontScale, 0f);
        assertEquals(base.densityDpi, wrapped.densityDpi);
        assertEquals(Resources.getSystem().getDisplayMetrics().densityDpi,
                app.getResources().getDisplayMetrics().densityDpi);
    }

    @Test
    public void largeWrapScalesFontMoreThanDensity() {
        UiScale.save(app, UiScale.Size.LARGE);
        int baseDpi = app.getResources().getDisplayMetrics().densityDpi;
        float baseFont = app.getResources().getConfiguration().fontScale;

        Context chrome = UiScale.wrap(app);
        Configuration cfg = chrome.getResources().getConfiguration();
        assertEquals(Math.round(baseDpi * 1.04f), cfg.densityDpi);
        assertEquals(baseFont * 1.18f, cfg.fontScale, 0.001f);
        assertTrue("font factor exceeds density factor",
                UiScale.fontFactor(UiScale.Size.LARGE) > UiScale.densityFactor(UiScale.Size.LARGE));
        assertTrue(UiScale.fontFactor(UiScale.Size.LARGER)
                > UiScale.densityFactor(UiScale.Size.LARGER));
    }
}
