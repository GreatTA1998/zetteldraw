package com.zetteldraw.penpoc;

/**
 * Fixed notebook page coordinates. Strokes in {@code .zdl} live in this space
 * (Go 7 Color II drawing area). Devices only map the page into the viewport —
 * letterbox / scale-to-fit, never bake device pixels into the log.
 *
 * <p>Scale is {@code min(1, fit)} so a smaller page on a bigger device imprints
 * as-is (centered); a bigger page on a smaller device shrinks without distorting
 * stroke geometry.
 */
final class PageSpace {
    /** Canonical page width (Go 7 Color II drawing area). */
    static final int WIDTH = 1264;
    /** Canonical new-slice height (Go 7 Color II drawing area under the bars). */
    static final int HEIGHT = 1420;

    final float scale;
    final float originX;

    private PageSpace(float scale, float originX) {
        this.scale = scale;
        this.originX = originX;
    }

    /** Identity mapping (scale 1, origin 0) until the first real layout. */
    static PageSpace identity() {
        return new PageSpace(1f, 0f);
    }

    /**
     * Uniform scale-to-fit of {@link #WIDTH}×{@link #HEIGHT} into the viewport,
     * never upscaling. Centers horizontally when the scaled page is narrower.
     */
    static PageSpace fit(int viewW, int viewH) {
        if (viewW <= 0 || viewH <= 0) {
            return identity();
        }
        float scale = Math.min(1f, Math.min(viewW / (float) WIDTH, viewH / (float) HEIGHT));
        float originX = (viewW - WIDTH * scale) * 0.5f;
        return new PageSpace(scale, originX);
    }

    int contentWidth() {
        return Math.max(1, Math.round(WIDTH * scale));
    }

    int surfaceSpan(int pageHeightPx) {
        return Math.max(1, Math.round(Math.max(1, pageHeightPx) * scale));
    }

    float toPageX(float surfaceX) {
        return (surfaceX - originX) / scale;
    }

    float toPageY(float surfaceY) {
        return surfaceY / scale;
    }

    float toSurfaceX(float pageX) {
        return pageX * scale + originX;
    }

    float toSurfaceY(float pageY) {
        return pageY * scale;
    }

    int toPageScroll(int surfaceScrollY) {
        return Math.round(surfaceScrollY / scale);
    }

    int toSurfaceScroll(int pageScrollY) {
        return Math.round(pageScrollY * scale);
    }
}
