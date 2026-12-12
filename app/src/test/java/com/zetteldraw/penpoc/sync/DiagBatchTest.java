package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DiagBatchTest {
    @Test
    public void cursorSkipsAlreadySentPrefix() {
        String all = "a\nb\nc\n";
        String first = DiagBatch.next(all, 0);
        assertEquals(all, first);
        assertEquals("", DiagBatch.next(all, first.length()));
        String grown = all + "d\n";
        assertEquals("d\n", DiagBatch.next(grown, first.length()));
    }

    @Test
    public void trimmedLogResetsCursorAndResends() {
        assertEquals(0, DiagBatch.clamp("kept\n", 40));
        assertEquals("kept\n", DiagBatch.next("kept\n", 40));
    }

    @Test
    public void batchStopsAtMaxCharsOnALineBoundary() {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < 8000; i++) {
            all.append("line-").append(i).append('\n');
        }
        String first = DiagBatch.next(all.toString(), 0);
        assertTrue(first.length() <= DiagBatch.MAX_CHARS);
        assertTrue(first.endsWith("\n"));
        String rest = DiagBatch.next(all.toString(), first.length());
        assertTrue(rest.length() > 0);
    }
}
