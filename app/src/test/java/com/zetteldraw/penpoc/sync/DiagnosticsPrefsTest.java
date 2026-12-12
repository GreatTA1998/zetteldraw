package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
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
    public void uploadStampSurvivesAStoredOffFlag() {
        Context ctx = ApplicationProvider.getApplicationContext();
        ctx.getSharedPreferences("zd_diagnostics", Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", false).apply();
        assertEquals(0L, DiagnosticsPrefs.lastUploadAt(ctx));
        DiagnosticsPrefs.markUploaded(ctx, 7);
        assertTrue(DiagnosticsPrefs.lastUploadAt(ctx) > 0L);
        assertTrue(DiagnosticsPrefs.launchAlreadyUploaded(ctx, 7));
        assertEquals("Send diagnostics",
                ctx.getString(com.zetteldraw.penpoc.R.string.settings_send_diagnostics));
    }
}
