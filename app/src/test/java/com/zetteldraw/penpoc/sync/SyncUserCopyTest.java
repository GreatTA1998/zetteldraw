package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class SyncUserCopyTest {
    @Test
    public void schemaMismatchIsPlainLanguage() {
        String copy = SyncUserCopy.prepareFailure(
                ApplicationProvider.getApplicationContext(),
                new SyncClient.SchemaMismatch(4));
        assertFalse(copy.toLowerCase().contains("schema"));
        assertFalse(copy.contains("4"));
        assertTrue(copy.toLowerCase().contains("update"));
    }

    @Test
    public void sessionExpiredAndNetwork() {
        var ctx = ApplicationProvider.getApplicationContext();
        assertTrue(SyncUserCopy.prepareFailure(ctx, new SyncClient.SessionExpired())
                .toLowerCase().contains("sign-in"));
        assertTrue(SyncUserCopy.prepareFailure(ctx, new IOException("failed to connect"))
                .toLowerCase().contains("server"));
        assertEquals(
                "Sync still has 2 change(s) waiting. Wait until caught up, then Prepare transfer again.",
                SyncUserCopy.prepareFailure(ctx, new IOException(
                        "Sync still has 2 change(s) waiting. Wait until caught up, then Prepare transfer again.")));
    }
}
