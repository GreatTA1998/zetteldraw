package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DiagnosticsPolicyTest {
    @Test
    public void streamsOnlyWhenTickedSignedInAndUnmetered() {
        assertFalse(DiagnosticsUploader.allow(false, true, true));
        assertFalse(DiagnosticsUploader.allow(true, false, true));
        assertFalse(DiagnosticsUploader.allow(true, true, false));
        assertTrue(DiagnosticsUploader.allow(true, true, true));
    }
}
