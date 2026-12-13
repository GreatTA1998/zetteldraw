package com.zetteldraw.poc;

import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * One replay. Page-1 points are copied out, then the caller can drop the paper.
 * Digest matches PageDigest and does not replay a second time.
 */
public final class PagePaint {
    private static byte[] heldBytes;
    private static NotebookPaper held;
    private static float[] xy = new float[0];
    private static int[] counts = new int[0];

    private PagePaint() {}

    public static String javaHeap() {
        Runtime rt = Runtime.getRuntime();
        long total = rt.totalMemory();
        long free = rt.freeMemory();
        return "java_used=" + (total - free)
                + " java_total=" + total
                + " java_max=" + rt.maxMemory();
    }

    public static int read(String path) throws Exception {
        drop();
        heldBytes = Files.readAllBytes(Path.of(path));
        return heldBytes.length;
    }

    public static String replayHeld(long readNs) throws Exception {
        if (heldBytes == null) throw new IllegalStateException("no log bytes");
        long t0 = System.nanoTime();
        held = NotebookPaper.replay(heldBytes);
        long replayNs = System.nanoTime() - t0;
        int n = heldBytes.length;
        heldBytes = null;
        return PageDigest.digestPaper(held, n, readNs, replayNs);
    }

    public static String open(String path) throws Exception {
        long t0 = System.nanoTime();
        read(path);
        long readNs = System.nanoTime() - t0;
        String digest = replayHeld(readNs);
        long t1 = System.nanoTime();
        pack();
        long packNs = System.nanoTime() - t1;
        return digest + "pack_ms=" + (packNs / 1_000_000.0) + "\npage1_floats=" + xy.length + "\n" + javaHeap() + "\n";
    }

    public static void pack() {
        if (held == null) throw new IllegalStateException("no paper");
        List<InkRenderer.InkStroke> strokes = held.touching(0);
        counts = new int[strokes.size()];
        int points = 0;
        for (int i = 0; i < strokes.size(); i++) {
            counts[i] = strokes.get(i).points.size();
            points += counts[i];
        }
        xy = new float[points * 2];
        int at = 0;
        for (InkRenderer.InkStroke stroke : strokes) {
            for (var point : stroke.points) {
                xy[at++] = point.x;
                xy[at++] = point.y;
            }
        }
    }

    public static void dropPaper() {
        held = null;
        heldBytes = null;
    }

    public static float[] pageXY() {
        return xy;
    }

    public static int[] pageCounts() {
        return counts;
    }

    public static void release() {
        drop();
    }

    private static void drop() {
        held = null;
        heldBytes = null;
        xy = new float[0];
        counts = new int[0];
    }
}
