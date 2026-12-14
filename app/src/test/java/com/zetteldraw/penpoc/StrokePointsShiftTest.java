package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class StrokePointsShiftTest {
    @Test
    public void longShiftChainsKeepInOrderFloatSums() {
        StrokePoints points = new StrokePoints(3);
        points.addRaw(0.1f, 1000.3f, 0.5f, 2f, 1, 2, 1_700_000_000_000L);
        points.addRaw(123.457f, 2000.7f, 0.5f, 2f, 1, 2, 1_700_000_000_016L);
        float[] x = {0.1f, 123.457f};
        float[] y = {1000.3f, 2000.7f};
        for (int move = 0; move < 40; move++) {
            float dx = move % 3 == 0 ? 0f : 0.37f * move;
            float dy = -1872.13f - move;
            points = points.shifted(dx, dy);
            for (int i = 0; i < x.length; i++) {
                x[i] += dx;
                y[i] += dy;
            }
        }
        for (int i = 0; i < x.length; i++) {
            assertEquals(Float.floatToIntBits(x[i]), Float.floatToIntBits(points.xAt(i)));
            assertEquals(Float.floatToIntBits(y[i]), Float.floatToIntBits(points.yAt(i)));
        }
        assertEquals(1_700_000_000_016L, points.timeAt(1));
    }
}
