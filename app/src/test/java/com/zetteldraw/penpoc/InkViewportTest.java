package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.zetteldraw.penpoc.data.NotebookPaper;

import org.junit.Test;

import java.util.Arrays;

public class InkViewportTest {
    /** A surface half the page's width: the page shrinks to 0.5. */
    private static final int HALF = NotebookPaper.PAGE_WIDTH / 2;
    private final Board a = new Board("a", 1L);
    private final Board b = new Board("b", 2L);
    private final Board c = new Board("c", 3L);

    private InkViewport.Layout layout(Board... pages) {
        return layout(NotebookPaper.PAGE_WIDTH, pages);
    }

    private InkViewport.Layout layout(int width, Board... pages) {
        int[] heights = new int[pages.length];
        Arrays.fill(heights, 1000);
        return new InkViewport.Layout(Arrays.asList(pages), heights, 24, width, NotebookPaper.PAGE_WIDTH);
    }

    @Test
    public void surfacePointsMapThroughTheScrollTheyWereDrawnAt() {
        InkViewport top = new InkViewport(layout(a, b), 0);
        InkViewport scrolled = top.withScroll(800);

        assertEquals(0, top.pageIndexAt(900f));
        assertEquals(900f, top.paperY(900f), 0f);

        assertEquals("the same surface point is on page 2 after scrolling", 1, scrolled.pageIndexAt(900f));
        assertEquals(1700f, scrolled.paperY(900f), 0f);
        assertEquals(50f, scrolled.paperX(50f), 0f);
    }

    @Test
    public void thePageIsNeverStretchedAndShrinksOnlyToFitTheWidth() {
        assertEquals("same device", 1f, InkViewport.scaleFor(1860, 1860), 0f);
        assertEquals("wider: centre unscaled", 1f, InkViewport.scaleFor(1860, 1264), 0f);
        assertEquals("narrower: shrink by width", 824f / 1860f, InkViewport.scaleFor(824, 1860), 1e-6f);
        assertEquals("Go 7 legacy on Palma", 824f / 1264f, InkViewport.scaleFor(824, 1264), 1e-6f);
        assertEquals("not laid out yet", 1f, InkViewport.scaleFor(0, 1264), 0f);
    }

    @Test
    public void shareScaleKeepsNormalPagesFullAndCapsTallSlices() {
        int max = InkViewport.MAX_SHARE_PIXELS;
        assertEquals(1f, InkViewport.shareScale(NotebookPaper.PAGE_WIDTH, 1680, max), 0f);
        assertEquals(1f, InkViewport.shareScale(0, 0, max), 0f);
        float tall = InkViewport.shareScale(NotebookPaper.PAGE_WIDTH, NotebookPaper.MAX_SLICE_HEIGHT, max);
        assertTrue(tall < 1f);
        int w = Math.max(1, (int) (NotebookPaper.PAGE_WIDTH * tall));
        int h = Math.max(1, (int) (NotebookPaper.MAX_SLICE_HEIGHT * tall));
        assertTrue((long) w * h <= max);
        assertTrue(w < NotebookPaper.PAGE_WIDTH || h < NotebookPaper.MAX_SLICE_HEIGHT);
        assertEquals(1f, InkViewport.shareScale(NotebookPaper.PAGE_WIDTH, 1680, 0), 0f);
    }

    @Test
    public void aShrunkPageMapsStrokesWithoutDistortion() {
        InkViewport half = new InkViewport(layout(HALF, a, b), 300);

        assertEquals(1200f, half.paperY(300f), 0f);
        assertEquals(1, half.pageIndexAt(300f));
        assertEquals("surface and paper round-trip", 300f, half.surfaceY(half.paperY(300f)), 0f);
        // A diagonal stays a diagonal: x and y scale by the same factor.
        assertEquals(half.paperX(60f) - half.paperX(10f), half.paperY(60f) - half.paperY(10f), 0f);
        assertEquals(500, half.surfaceHeight(0));
        assertEquals(1000, new InkViewport(layout(a), 0).surfaceHeight(0));
    }

    @Test
    public void theGapBelowAPageBelongsToThatPage() {
        InkViewport view = new InkViewport(layout(a, b), 0);
        assertEquals(0, view.pageIndexAt(1010f));
        assertEquals(1, view.pageIndexAt(1024f));
        assertEquals(-1, view.pageIndexAt(5000f));
        assertEquals(-1, new InkViewport(layout(a), 0).pageIndexAt(-5f));
    }

    @Test
    public void appendingAPageKeepsEveryStrokeMapping() {
        InkViewport before = new InkViewport(layout(a, b), 300);
        InkViewport longer = new InkViewport(layout(a, b, c), before.scrollY);
        assertTrue(before.mapsLike(longer));
        // The longer list is not a subset of the shorter one — callers that ask
        // whether geometry remapped must use shown.mapsLike(next), not the reverse.
        assertFalse("next.mapsLike(shown) is the wrong direction for an append",
                longer.mapsLike(before));
        assertTrue(before.mapsLike(before.withScroll(300)));
        assertFalse("scrolling remaps", before.mapsLike(before.withScroll(301)));
        assertFalse("another list remaps", before.mapsLike(new InkViewport(layout(c), before.scrollY)));
        assertFalse("a page moved remaps", before.mapsLike(new InkViewport(layout(b, a), before.scrollY)));
        assertFalse("a new scale remaps", before.mapsLike(new InkViewport(layout(HALF, a, b), before.scrollY)));
        int[] taller = {1000, 1400};
        assertFalse("a page resized remaps", before.mapsLike(new InkViewport(
                new InkViewport.Layout(Arrays.asList(a, b), taller, 24, NotebookPaper.PAGE_WIDTH,
                        NotebookPaper.PAGE_WIDTH), before.scrollY)));
    }

    @Test
    public void visibleRangeFollowsScroll() {
        InkViewport view = new InkViewport(layout(a, b, c), 1500);
        assertEquals(1, view.firstVisible());
        assertEquals(2, view.lastVisible(900));
        assertEquals(1024f - 1500f, view.surfaceY(view.layout.tops[1]), 0f);
        assertSame(b, view.page(view.firstVisible()));

        InkViewport half = new InkViewport(layout(HALF, a, b, c), 750);
        assertEquals("scroll is in surface pixels", 1, half.firstVisible());
        assertEquals(2, half.lastVisible(450));
    }
}
