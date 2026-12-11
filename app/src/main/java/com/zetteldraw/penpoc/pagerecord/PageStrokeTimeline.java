package com.zetteldraw.penpoc.pagerecord;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Read-only timing view over a stroke snapshot. Uses point timestamps already
 * stored in ink; does not write a sidecar into .zdl. When a stroke has no
 * usable span (single point / zero dt), it gets a 40ms placeholder so replay
 * still advances — tradeoff documented in the PoC report.
 */
public final class PageStrokeTimeline {
    public static final long PLACEHOLDER_STROKE_MS = 40L;
    public static final long GAP_MS = 80L;

    public final long durationMs;
    public final long t0;
    private final List<InkRenderer.InkStroke> strokes;
    private final long[] strokeStartMs;
    private final long[] strokeEndMs;

    private PageStrokeTimeline(List<InkRenderer.InkStroke> strokes, long t0, long[] start, long[] end,
            long durationMs) {
        this.strokes = strokes;
        this.t0 = t0;
        this.strokeStartMs = start;
        this.strokeEndMs = end;
        this.durationMs = durationMs;
    }

    public static PageStrokeTimeline from(List<InkRenderer.InkStroke> strokes) {
        List<InkRenderer.InkStroke> copy = strokes == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(strokes));
        int n = copy.size();
        long[] start = new long[n];
        long[] end = new long[n];
        if (n == 0) {
            return new PageStrokeTimeline(copy, 0L, start, end, 500L);
        }
        long t0 = Long.MAX_VALUE;
        for (InkRenderer.InkStroke s : copy) {
            if (s.points.isEmpty()) {
                continue;
            }
            t0 = Math.min(t0, s.points.get(0).timestamp);
        }
        if (t0 == Long.MAX_VALUE) {
            t0 = 0L;
        }
        long cursor = 0L;
        boolean usedWall = hasWallSpan(copy, t0);
        for (int i = 0; i < n; i++) {
            InkRenderer.InkStroke s = copy.get(i);
            if (s.points.isEmpty()) {
                start[i] = cursor;
                end[i] = cursor + PLACEHOLDER_STROKE_MS;
                cursor = end[i] + GAP_MS;
                continue;
            }
            long s0 = s.points.get(0).timestamp - t0;
            long s1 = s.points.get(s.points.size() - 1).timestamp - t0;
            if (!usedWall || s1 < s0) {
                start[i] = cursor;
                end[i] = cursor + PLACEHOLDER_STROKE_MS;
            } else if (s1 == s0) {
                start[i] = Math.max(0L, s0);
                end[i] = start[i] + PLACEHOLDER_STROKE_MS;
            } else {
                start[i] = Math.max(0L, s0);
                end[i] = Math.max(start[i] + 1L, s1);
            }
            cursor = Math.max(cursor, end[i] + GAP_MS);
        }
        long duration = Math.max(500L, cursor);
        return new PageStrokeTimeline(copy, t0, start, end, duration);
    }

    /**
     * Wall-clock window for a live Record session: ink already present before
     * {@code wallStartMs} is fully visible from t=0; strokes drawn during the
     * window appear as their absolute timestamps advance — same clock as mic.
     */
    public static PageStrokeTimeline fromWallWindow(List<InkRenderer.InkStroke> strokes,
            long wallStartMs, long wallEndMs) {
        List<InkRenderer.InkStroke> copy = strokes == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(strokes));
        long duration = Math.max(500L, wallEndMs - wallStartMs);
        int n = copy.size();
        long[] start = new long[n];
        long[] end = new long[n];
        for (int i = 0; i < n; i++) {
            InkRenderer.InkStroke s = copy.get(i);
            if (s.points.isEmpty()) {
                start[i] = 0L;
                end[i] = 0L;
                continue;
            }
            long s0 = s.points.get(0).timestamp - wallStartMs;
            long s1 = s.points.get(s.points.size() - 1).timestamp - wallStartMs;
            if (s1 < 0L) {
                // Fully drawn before record started.
                start[i] = 0L;
                end[i] = 0L;
            } else {
                start[i] = Math.max(0L, s0);
                end[i] = Math.max(start[i] + 1L, Math.min(duration, Math.max(s1, start[i] + 1L)));
            }
        }
        return new PageStrokeTimeline(copy, wallStartMs, start, end, duration);
    }

    public int strokeCount() {
        return strokes.size();
    }

    public List<InkRenderer.InkStroke> strokes() {
        return strokes;
    }

    /** Strokes/points visible at {@code tMs} into the replay (0 = start). */
    public List<InkRenderer.InkStroke> visibleAt(long tMs) {
        ArrayList<InkRenderer.InkStroke> out = new ArrayList<>();
        for (int i = 0; i < strokes.size(); i++) {
            if (tMs < strokeStartMs[i]) {
                continue;
            }
            InkRenderer.InkStroke full = strokes.get(i);
            if (tMs >= strokeEndMs[i]) {
                out.add(full);
                continue;
            }
            InkRenderer.InkStroke partial = truncate(full, strokeStartMs[i], tMs);
            if (partial != null) {
                out.add(partial);
            }
        }
        return out;
    }

    private static boolean hasWallSpan(List<InkRenderer.InkStroke> strokes, long t0) {
        long max = 0L;
        for (InkRenderer.InkStroke s : strokes) {
            if (s.points.size() < 2) {
                continue;
            }
            long span = s.points.get(s.points.size() - 1).timestamp - t0;
            if (span > max) {
                max = span;
            }
        }
        return max >= 20L;
    }

    private static InkRenderer.InkStroke truncate(InkRenderer.InkStroke stroke, long strokeStartMs,
            long tMs) {
        ArrayList<TouchPoint> pts = new ArrayList<>();
        float[] widths = stroke.widthCopy();
        long wallTarget = stroke.points.get(0).timestamp + Math.max(0L, tMs - strokeStartMs);
        for (int i = 0; i < stroke.points.size(); i++) {
            TouchPoint p = stroke.points.get(i);
            if (p.timestamp > wallTarget && pts.size() >= 1) {
                break;
            }
            pts.add(new TouchPoint(p));
            if (pts.size() == 1 && p.timestamp > wallTarget) {
                break;
            }
        }
        if (pts.isEmpty()) {
            return null;
        }
        float[] w = new float[pts.size()];
        System.arraycopy(widths, 0, w, 0, w.length);
        return InkRenderer.strokeWithWidths(stroke.id, pts, w, stroke.color);
    }
}
