package com.zetteldraw.penpoc;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PageSpaceTest {
    @Test
    public void largerViewportImprintsAsIsCentered() {
        // Note Air–class viewport bigger than Go 7 page → scale 1, letterbox X.
        PageSpace space = PageSpace.fit(1860, 2200);
        assertEquals(1f, space.scale, 0f);
        assertEquals((1860 - PageSpace.WIDTH) / 2f, space.originX, 0.01f);
        assertEquals(PageSpace.WIDTH, space.contentWidth());
        assertEquals(100f, space.toPageX(space.toSurfaceX(100f)), 0.01f);
    }

    @Test
    public void smallerViewportShrinksUniformly() {
        PageSpace space = PageSpace.fit(632, 710);
        assertTrue(space.scale < 1f);
        assertEquals(632 / (float) PageSpace.WIDTH, space.scale, 0.001f);
        assertEquals(0f, space.originX, 0.01f);
        // No distortion: same scale on X and Y.
        assertEquals(200f, space.toPageY(space.toSurfaceY(200f)), 0.01f);
        assertEquals(50f, space.toPageX(space.toSurfaceX(50f)), 0.01f);
    }

    @Test
    public void go7SizedViewportIsIdentity() {
        PageSpace space = PageSpace.fit(PageSpace.WIDTH, PageSpace.HEIGHT);
        assertEquals(1f, space.scale, 0f);
        assertEquals(0f, space.originX, 0f);
    }
}
