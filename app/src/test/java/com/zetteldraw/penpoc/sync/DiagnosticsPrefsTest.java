package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class DiagnosticsPrefsTest {
    @Test
    public void checkboxDefaultsOffAndCursorSurvives() {
        Context ctx = ApplicationProvider.getApplicationContext();
        ctx.getSharedPreferences("zd_diagnostics", Context.MODE_PRIVATE).edit().clear().apply();
        assertFalse(DiagnosticsPrefs.enabled(ctx));
        DiagnosticsPrefs.setEnabled(ctx, true);
        assertTrue(DiagnosticsPrefs.enabled(ctx));
        DiagnosticsPrefs.setEnabled(ctx, false);
        assertFalse(DiagnosticsPrefs.enabled(ctx));
        DiagnosticsPrefs.setCursor(ctx, 12);
        assertEquals(12, DiagnosticsPrefs.cursor(ctx));
        assertEquals("Stream diagnostics automatically (Wi-Fi only)",
                ctx.getString(com.zetteldraw.penpoc.R.string.settings_send_diagnostics));
    }

    @Test
    public void unsetCheckboxIsOnOnlyForTheOwnerAccount() {
        Context ctx = ApplicationProvider.getApplicationContext();
        ctx.getSharedPreferences("zd_diagnostics", Context.MODE_PRIVATE).edit().clear().apply();
        ctx.getSharedPreferences("zetteldraw_sync", Context.MODE_PRIVATE).edit().clear()
                .putString("google_sub", "107887656487385459243").apply();
        assertTrue(DiagnosticsPrefs.enabled(ctx));
        DiagnosticsPrefs.setEnabled(ctx, false);
        assertFalse(DiagnosticsPrefs.enabled(ctx));
    }
}
