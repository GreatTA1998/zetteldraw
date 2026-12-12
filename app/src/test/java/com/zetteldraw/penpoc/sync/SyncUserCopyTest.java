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
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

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
        assertTrue(SyncUserCopy.prepareFailure(ctx, new UnknownHostException("zetteldraw-sync.onrender.com"))
                .toLowerCase().contains("reach"));
        assertTrue(SyncUserCopy.prepareFailure(ctx, new IOException("failed to connect to /192.0.2.1"))
                .toLowerCase().contains("reach"));
        assertEquals(
                "Sync still has 2 change(s) waiting. Wait until caught up, then Prepare transfer again.",
                SyncUserCopy.prepareFailure(ctx, new IOException(
                        "Sync still has 2 change(s) waiting. Wait until caught up, then Prepare transfer again.")));
    }

    @Test
    public void serverPlainMessageNotMislabelledUnreachable() {
        var ctx = ApplicationProvider.getApplicationContext();
        String backup = "Cloud backup not ready. Wait until notebooks are in the cloud, then Prepare transfer again.";
        assertEquals(backup, SyncUserCopy.prepareFailure(ctx, new IOException(backup)));
        assertTrue(SyncUserCopy.prepareFailure(ctx, new SocketTimeoutException("timeout"))
                .toLowerCase().contains("server"));
        assertTrue(SyncUserCopy.prepareFailure(ctx,
                        new IOException("POST /sync/prepare-transfer -> 502: bad gateway"))
                .toLowerCase().contains("server"));
        assertFalse(SyncUserCopy.prepareFailure(ctx, new SocketTimeoutException("timeout"))
                .toLowerCase().contains("reach"));
        assertTrue(SyncUserCopy.prepareFailure(ctx,
                        new IOException("PUT /sync/blob/abc -> 500: {\"error\":\"internal\"}"))
                .toLowerCase().contains("upload"));
    }

    @Test
    public void prepareFailureDetailKeepsClassAndMessage() {
        assertEquals("IOException: Cloud backup not ready",
                SyncUserCopy.prepareFailureDetail(new IOException("Cloud backup not ready")));
        assertEquals("SocketTimeoutException",
                SyncUserCopy.prepareFailureDetail(new SocketTimeoutException()));
    }

    @Test
    public void restoreFailureMapsHandoffNetworkBlobAndTimeout() {
        var ctx = ApplicationProvider.getApplicationContext();
        assertTrue(SyncUserCopy.restoreWriterBlock(ctx,
                        "This device is not the live writer. Prepare transfer, then Hand off on the web.")
                .toLowerCase().contains("hand off"));
        String nextBlock = SyncUserCopy.restoreNextStepForBlock(ctx).toLowerCase();
        assertTrue(nextBlock.contains("hand off"));
        assertTrue("copy must warn against wipe", nextBlock.contains("do not clear"));
        assertTrue(SyncUserCopy.restoreFailure(ctx, new SocketTimeoutException("Read timed out"))
                .toLowerCase().contains("timed out"));
        assertTrue(SyncUserCopy.restoreFailure(ctx,
                        new IOException("downloaded blob hash mismatch for abc"))
                .toLowerCase().contains("hash"));
        String nextNet = SyncUserCopy.restoreNextStep(ctx, new UnknownHostException("x")).toLowerCase();
        assertTrue(nextNet.contains("wi"));
        assertTrue("copy must warn against wipe", nextNet.contains("do not clear"));
    }

    @Test
    public void sotBannerLiveAndFrozenCopy() {
        var ctx = ApplicationProvider.getApplicationContext();
        long since = 1_704_067_200_000L; // 2024-01-01 00:00 UTC; HH:mm is local
        String live = SyncUserCopy.sotBanner(ctx, true, "GoColor7_2", since);
        assertTrue(live.startsWith("Source of truth: this device since "));
        assertTrue(live.contains(":"));
        String frozen = SyncUserCopy.sotBanner(ctx, false, "GoColor7_2", since);
        assertTrue(frozen.contains("Not your live device"));
        assertTrue(frozen.contains("GoColor7_2"));
        assertTrue(frozen.contains("Hand off to switch"));
    }
}
