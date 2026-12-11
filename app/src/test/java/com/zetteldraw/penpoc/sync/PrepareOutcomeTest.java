package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PrepareOutcomeTest {
    private Context ctx;

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        PrepareOutcome.clear(ctx);
    }

    @Test
    public void successPersistsUntilNewerOutbox() {
        long at = System.currentTimeMillis() - 60_000L;
        PrepareOutcome.markSuccess(ctx, at, 10L);
        String line = PrepareOutcome.line(ctx, 10L, true);
        assertNotNull(line);
        assertTrue(line.toLowerCase().contains("ready to hand off"));
        assertTrue(line.toLowerCase().contains("synced"));
        assertNull("outbox queued after prepare clears success",
                PrepareOutcome.line(ctx, 11L, true));
        assertNull(PrepareOutcome.line(ctx, 0L, true));
    }

    @Test
    public void successClearsWhenNotWriter() {
        PrepareOutcome.markSuccess(ctx, System.currentTimeMillis(), 0L);
        assertNull(PrepareOutcome.line(ctx, 0L, false));
    }

    @Test
    public void failureKeepsReasonAcrossUnprepared() {
        PrepareOutcome.markFailure(ctx, System.currentTimeMillis(),
                "Couldn't reach the server. Try again.");
        assertEquals("Couldn't reach the server. Try again.",
                PrepareOutcome.line(ctx, Long.MAX_VALUE, false));
        assertEquals("Couldn't reach the server. Try again.",
                PrepareOutcome.line(ctx, 0L, true));
    }

    @Test
    public void emptyFailureFallsBackToGeneric() {
        PrepareOutcome.markFailure(ctx, System.currentTimeMillis(), "");
        String line = PrepareOutcome.line(ctx, 0L, true);
        assertNotNull(line);
        assertFalse(line.isEmpty());
        assertTrue(line.toLowerCase().contains("prepare"));
    }

    @Test
    public void nextOutcomeReplacesPrevious() {
        PrepareOutcome.markFailure(ctx, 1L, "old");
        PrepareOutcome.markSuccess(ctx, System.currentTimeMillis(), 0L);
        String line = PrepareOutcome.line(ctx, 0L, true);
        assertNotNull(line);
        assertTrue(line.toLowerCase().contains("ready"));
        assertFalse(line.contains("old"));
    }
}
