package com.zetteldraw.penpoc;

import com.zetteldraw.penpoc.data.NotebookPaper;

import java.util.List;

/**
 * One notebook's pages as flat arrays for the web canvas: each page lists
 * the strokes {@link NotebookPaper#touching} gives Boox's renderer, with the
 * widths InkRenderer measured. Built per call and handed off; not retained.
 */
public final class WebPaint {
    public final float[] xy;
    public final float[] widths;
    public final int[] counts;
    /** Stroke index where each page starts; one extra entry closes the last page. */
    public final int[] strokeAt;

    private WebPaint(float[] xy, float[] widths, int[] counts, int[] strokeAt) {
        this.xy = xy;
        this.widths = widths;
        this.counts = counts;
        this.strokeAt = strokeAt;
    }

    public static WebPaint of(NotebookPaper paper, List<Board> pages) {
        int strokes = 0;
        int points = 0;
        for (Board page : pages) {
            for (InkRenderer.InkStroke stroke : paper.touching(page.sliceIndex())) {
                strokes++;
                points += stroke.pointCount();
            }
        }
        float[] xy = new float[points * 2];
        float[] widths = new float[points];
        int[] counts = new int[strokes];
        int[] strokeAt = new int[pages.size() + 1];
        int s = 0;
        int p = 0;
        for (int i = 0; i < pages.size(); i++) {
            strokeAt[i] = s;
            for (InkRenderer.InkStroke stroke : paper.touching(pages.get(i).sliceIndex())) {
                int n = stroke.pointCount();
                counts[s++] = n;
                for (int k = 0; k < n; k++, p++) {
                    xy[p * 2] = stroke.xAt(k);
                    xy[p * 2 + 1] = stroke.yAt(k);
                    widths[p] = stroke.widths == null || k >= stroke.widths.length ? stroke.maxWidth : stroke.widths[k];
                }
            }
        }
        strokeAt[pages.size()] = s;
        return new WebPaint(xy, widths, counts, strokeAt);
    }
}
