package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;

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
        assertFalse(UiScale.bold(app));
        assertEquals(1f, UiScale.fontFactor(UiScale.Size.NORMAL), 0f);

        assertTrue(UiScale.save(app, UiScale.Size.LARGE));
        assertEquals(1.18f, UiScale.fontFactor(UiScale.Size.LARGE), 0f);
        assertEquals(1.04f, UiScale.densityFactor(UiScale.Size.LARGE), 0f);

        assertTrue(UiScale.save(app, UiScale.Size.LARGEST));
        assertEquals(1.45f, UiScale.fontFactor(UiScale.Size.LARGEST), 0f);
        assertEquals(1.12f, UiScale.densityFactor(UiScale.Size.LARGEST), 0f);
        assertEquals(4, UiScale.Size.values().length);
    }

    @Test
    public void normalBoldOffWrapIsIdentity() {
        assertSame(app, UiScale.wrap(app));
        assertFalse(UiScale.bold(app));
    }

    @Test
    public void boldOnWrapsEvenAtNormal() {
        assertTrue(UiScale.saveBold(app, true));
        Context chrome = UiScale.wrap(app);
        assertNotSame(app, chrome);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            assertEquals(UiScale.BOLD_WEIGHT,
                    chrome.getResources().getConfiguration().fontWeightAdjustment);
        }
        // Size stays Normal — density untouched.
        assertEquals(app.getResources().getDisplayMetrics().densityDpi,
                chrome.getResources().getDisplayMetrics().densityDpi);
        assertEquals(app.getResources().getConfiguration().fontScale,
                chrome.getResources().getConfiguration().fontScale, 0f);
    }

    @Test
    public void largeWrapScalesFontMoreThanDensity() {
        UiScale.save(app, UiScale.Size.LARGE);
        int baseDpi = app.getResources().getDisplayMetrics().densityDpi;
        float baseFont = app.getResources().getConfiguration().fontScale;

        Configuration cfg = UiScale.wrap(app).getResources().getConfiguration();
        assertEquals(Math.round(baseDpi * 1.04f), cfg.densityDpi);
        assertEquals(baseFont * 1.18f, cfg.fontScale, 0.001f);
        assertTrue(UiScale.fontFactor(UiScale.Size.LARGEST)
                > UiScale.densityFactor(UiScale.Size.LARGEST));
    }
}
