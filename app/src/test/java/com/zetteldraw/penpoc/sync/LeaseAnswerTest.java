package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Lease holder stays live unless the server names a different writer. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class LeaseAnswerTest {
    @Test
    public void emptyWriterIdKeepsLastLiveState() {
        var ctx = ApplicationProvider.getApplicationContext();
        SyncConfig.noteLease(ctx, true, "", "GoColor7_2", 1_704_067_200_000L);
        assertFalse(SyncConfig.noteWriterAnswer(ctx, "device-live", "", "GoColor7_2", 1L));
        assertTrue(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.writerBlockMessage(ctx).isEmpty());
    }

    @Test
    public void otherDeviceIdIsAnExplicitFreeze() {
        var ctx = ApplicationProvider.getApplicationContext();
        SyncConfig.noteLease(ctx, true, "", "GoColor7_2", 1_704_067_200_000L);
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-play", "device-live", "GoColor7_2", 9L));
        assertFalse(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "cloud", "Cloud", 10L));
        assertFalse(SyncConfig.liveWriter(ctx));
        assertFalse(SyncConfig.writerBlockMessage(ctx).isEmpty());
    }

    @Test
    public void writerBlockAloneIsTheFrozenState() {
        var ctx = ApplicationProvider.getApplicationContext();
        ctx.getSharedPreferences("zetteldraw_sync", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean("live_writer", true).putString("writer_block_msg", "handed off").apply();
        assertFalse(SyncConfig.liveWriter(ctx));
        SyncConfig.setWriterBlockMessage(ctx, "");
        assertTrue(SyncConfig.liveWriter(ctx));
    }

    @Test
    public void matchingDeviceIdClearsAStaleBlock() {
        var ctx = ApplicationProvider.getApplicationContext();
        SyncConfig.noteLease(ctx, false, "not live", "GoColor7_2", 1L);
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "device-live", "GoColor7_2", 2L));
        assertTrue(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.writerBlockMessage(ctx).isEmpty());
    }

    @Test
    public void handoffOpenFreezesEvenWhenDeviceIdStillMatches() {
        var ctx = ApplicationProvider.getApplicationContext();
        SyncConfig.noteLease(ctx, true, "", "GoColor7_2", 1L);
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "device-live", "GoColor7_2", 2L,
                true, true, "handoff_open"));
        assertFalse(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.HANDOFF_READ_ONLY.equals(SyncConfig.writerBlockMessage(ctx)));
        String failed = "Can't apply the web page edits: downloaded blob hash mismatch for abc. Discard them on zetteldraw.com, or restart Zetteldraw to try again.";
        SyncConfig.noteLease(ctx, false, failed, "Cloud", 2L);
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "cloud", "Cloud", 2L,
                true, false, "handoff_open"));
        assertTrue(failed.equals(SyncConfig.writerBlockMessage(ctx)));
    }

    @Test
    public void preparedSealBlocksDrawingUntilTheServerClearsIt() {
        var ctx = ApplicationProvider.getApplicationContext();
        SyncConfig.sealForHandoff(ctx);
        assertFalse(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "device-live", "GoColor7_2", 3L,
                false, true, "live"));
        assertFalse(SyncConfig.liveWriter(ctx));
        assertTrue(SyncConfig.noteWriterAnswer(ctx, "device-live", "device-live", "GoColor7_2", 4L,
                false, false, "live"));
        assertTrue(SyncConfig.liveWriter(ctx));
    }
}
