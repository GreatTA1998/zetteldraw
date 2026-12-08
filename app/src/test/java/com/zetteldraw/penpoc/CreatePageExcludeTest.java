package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Rect;
import android.view.MotionEvent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * + Create block shares page-chrome TouchHelper hole math; stylus vs finger
 * tool-type must route the same click path (PageScroller uses {@link PageInkView#isStylus}).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class CreatePageExcludeTest {

    @Test
    public void chromeExcludeRectPadsInInkCoordinates() {
        // origin (10,20), chrome at screen (40,80) size 100×56, pad 2
        Rect hole = CanvasActivity.chromeExcludeRect(10, 20, 40, 80, 100, 56, 2);
        assertEquals(28, hole.left);
        assertEquals(58, hole.top);
        assertEquals(132, hole.right);
        assertEquals(118, hole.bottom);
    }

    @Test
    public void stylusToolTypesMatchPageScrollerGateFingerDoesNot() {
        MotionEvent stylus = tool(MotionEvent.TOOL_TYPE_STYLUS);
        MotionEvent eraser = tool(MotionEvent.TOOL_TYPE_ERASER);
        MotionEvent finger = tool(MotionEvent.TOOL_TYPE_FINGER);
        try {
            assertTrue(PageInkView.isStylus(stylus));
            assertTrue(PageInkView.isStylus(eraser));
            assertFalse(PageInkView.isStylus(finger));
        } finally {
            stylus.recycle();
            eraser.recycle();
            finger.recycle();
        }
    }

    private static MotionEvent tool(int toolType) {
        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = toolType;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = 1f;
        coords.y = 1f;
        return MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 1,
                new MotionEvent.PointerProperties[]{props},
                new MotionEvent.PointerCoords[]{coords},
                0, 0, 1f, 1f, 0, 0, 0, 0);
    }
}
