package com.zetteldraw.penpoc;

import com.zetteldraw.penpoc.data.NotebookPaper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * What the ink surface shows: a page layout plus the scroll offset. Immutable,
 * so a stroke can be converted with exactly the geometry that was on screen
 * while it was drawn, however late its points arrive.
 *
 * <p>Tops and heights are page space; {@link #scrollY} and surface points are
 * screen pixels, {@link Layout#scale} of them per page pixel.
 */
final class InkViewport {
    static final InkViewport EMPTY = new InkViewport(Layout.EMPTY, 0);
    /** Share PNG pixel cap (~32MB ARGB). Tall Ready slices downscale uniformly. */
    static final int MAX_SHARE_PIXELS = 8_388_608;

    /** Pages stacked top to bottom, each with its own height and a fixed gap below it. */
    static final class Layout {
        static final Layout EMPTY = new Layout(Collections.emptyList(), new int[0], 0, 0, NotebookPaper.PAGE_WIDTH);

        final List<Board> pages;
        /** Content y of each page's top edge. */
        final int[] tops;
        final int[] heights;
        final int gap;
        /** Screen pixels per page pixel: 1 when the page fits across the surface, less when it shrinks to fit. */
        final float scale;
        private final HashMap<String, Integer> indexById = new HashMap<>();

        /** Surface {@code width} maps onto the notebook's stored {@code pageWidth}. */
        Layout(List<Board> pages, int[] pageHeights, int gap, int width, int pageWidth) {
            this.pages = Collections.unmodifiableList(new ArrayList<>(pages));
            this.gap = Math.max(0, gap);
            this.scale = scaleFor(width, pageWidth);
            tops = new int[pages.size()];
            heights = new int[pages.size()];
            int y = 0;
            for (int i = 0; i < pages.size(); i++) {
                tops[i] = y;
                heights[i] = Math.max(1, pageHeights[i]);
                y += heights[i] + this.gap;
                indexById.put(pages.get(i).id, i);
            }
        }

        int size() {
            return pages.size();
        }

        int indexOf(String pageId) {
            Integer index = indexById.get(pageId);
            return index == null ? -1 : index;
        }
    }

    /** Wider → center unscaled; narrower → shrink by width only. Never stretch. */
    static float scaleFor(int surfaceWidth, int pageWidth) {
        if (surfaceWidth <= 0 || pageWidth <= 0) {
            return 1f;
        }
        return Math.min(1f, surfaceWidth / (float) pageWidth);
    }

    /**
     * Scale for sharing one page at its own width × height. {@code 1} when the
     * full page fits under {@code maxPixels}; otherwise downscales uniformly so
     * the bitmap cannot OOM on a tall slice.
     */
    static float shareScale(int pageWidth, int pageHeight, int maxPixels) {
        if (maxPixels <= 0) {
            return 1f;
        }
        long pixels = (long) Math.max(1, pageWidth) * Math.max(1, pageHeight);
        if (pixels <= maxPixels) {
            return 1f;
        }
        return (float) Math.sqrt(maxPixels / (double) pixels);
    }

    final Layout layout;
    final int scrollY;

    InkViewport(Layout layout, int scrollY) {
        this.layout = layout;
        this.scrollY = Math.max(0, scrollY);
    }

    InkViewport withScroll(int y) {
        return Math.max(0, y) == scrollY ? this : new InkViewport(layout, y);
    }

    boolean isEmpty() {
        return layout.pages.isEmpty();
    }

    Board page(int index) {
        return layout.pages.get(index);
    }

    float paperX(float surfaceX) {
        return surfaceX / layout.scale;
    }

    /** Content y under a surface y. On a one-sheet notebook that is paper y. */
    float paperY(float surfaceY) {
        return (surfaceY + scrollY) / layout.scale;
    }

    float surfaceY(float contentY) {
        return contentY * layout.scale - scrollY;
    }

    /** Page {@code index}'s height on the surface, rounded up so neighbours overlap instead of leaving a seam. */
    int surfaceHeight(int index) {
        return (int) Math.ceil(layout.heights[index] * layout.scale);
    }

    /** Page under a surface y (its gap below counts as the page), or -1. */
    int pageIndexAt(float surfaceY) {
        if (layout.pages.isEmpty()) {
            return -1;
        }
        float y = paperY(surfaceY);
        if (y < 0) {
            return -1;
        }
        int index = 0;
        while (index + 1 < layout.size() && layout.tops[index + 1] <= y) {
            index++;
        }
        return y < layout.tops[index] + layout.heights[index] + layout.gap ? index : -1;
    }

    int firstVisible() {
        float top = paperY(0);
        int index = 0;
        while (index < layout.size() && layout.tops[index] + layout.heights[index] + layout.gap <= top) {
            index++;
        }
        return index;
    }

    int lastVisible(int surfaceHeight) {
        float bottom = paperY(Math.max(1, surfaceHeight));
        int index = layout.size() - 1;
        while (index > 0 && layout.tops[index] > bottom) {
            index--;
        }
        return index;
    }

    /**
     * True when every page shown here sits at the same surface position in
     * {@code other}, so any stroke on those pages converts identically under
     * both (e.g. a blank page was appended after the last one).
     */
    boolean mapsLike(InkViewport other) {
        if (other == this) {
            return true;
        }
        if (scrollY != other.scrollY || layout.gap != other.layout.gap || layout.scale != other.layout.scale) {
            return false;
        }
        for (int i = 0; i < layout.size(); i++) {
            int j = other.layout.indexOf(layout.pages.get(i).id);
            if (j < 0 || other.layout.pages.get(j) != layout.pages.get(i)
                    || other.layout.tops[j] != layout.tops[i] || other.layout.heights[j] != layout.heights[i]) {
                return false;
            }
        }
        return true;
    }
}
