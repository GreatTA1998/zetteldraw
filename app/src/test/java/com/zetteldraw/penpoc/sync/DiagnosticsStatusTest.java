package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DiagnosticsStatusTest {
    @Test
    public void statusFollowsCheckboxSignInAndWifi() {
        assertEquals("Off", DiagnosticsUploader.status(false, true, true, "09:05"));
        assertEquals("Not signed in", DiagnosticsUploader.status(true, false, true, ""));
        assertEquals("Waiting for Wi-Fi", DiagnosticsUploader.status(true, true, false, ""));
        assertEquals("Streaming", DiagnosticsUploader.status(true, true, true, ""));
        assertEquals("Streaming - last sent 09:05",
                DiagnosticsUploader.status(true, true, true, "09:05"));
    }
}
