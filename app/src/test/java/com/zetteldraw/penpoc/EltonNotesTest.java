package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class EltonNotesTest {
    private Application app;

    @Before
    public void clearQueue() {
        app = ApplicationProvider.getApplicationContext();
        EltonNotes.clear(app);
    }

    @Test
    public void encodeRoundTripKeepsNewlines() {
        String raw = "hello\nline two\\slash";
        assertEquals(raw, EltonNotes.decode(EltonNotes.encode(raw)));
    }

    @Test
    public void enqueueAndPendingSurviveClearBoundary() {
        assertTrue(EltonNotes.pending(app).isEmpty());
        assertFalse(EltonNotes.enqueue(app, "  "));
        assertTrue(EltonNotes.enqueue(app, "dad note\nsecond line"));
        assertTrue(EltonNotes.enqueue(app, "second"));
        List<String> pending = EltonNotes.pending(app);
        assertEquals(2, pending.size());
        assertEquals("dad note\nsecond line", pending.get(0));
        assertEquals("second", pending.get(1));
        EltonNotes.clear(app);
        assertTrue(EltonNotes.pending(app).isEmpty());
    }
}
