package com.zetteldraw.poc;

import com.zetteldraw.penpoc.SliceDraw;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;

/**
 * One open sheet, same residency as the Boox: one log read, one replay,
 * strokes stay on the paper. Paint asks InkRenderer.drawAll for one slice.
 * At most three rendered pages stay cached.
 */
public final class PageSheet {
    private static final int CACHE = 3;
    private static NotebookPaper paper;
    private static final LinkedHashMap<Integer, float[]> cache = new LinkedHashMap<>(8, 0.75f, true);

    private PageSheet() {}

    public static String open(String path) throws Exception {
        cache.clear();
        paper = null;
        byte[] bytes = readFile(new File(path));
        long t0 = System.nanoTime();
        paper = NotebookPaper.replay(bytes);
        long replayNs = System.nanoTime() - t0;
        return PageDigest.digestPaper(paper, bytes.length, 0, replayNs);
    }

    public static int sliceCount() {
        return paper.sliceCount();
    }

    public static int pageWidth() {
        return paper.pageWidth;
    }

    public static int pageHeight(int slice) {
        return paper.heightAt(slice);
    }

    public static String sliceId(int slice) {
        return paper.sliceId(slice);
    }

    /** Packed draw batches from InkRenderer. Cached for the last three slices. */
    public static float[] render(int slice, float scale) {
        float[] hit = cache.get(slice);
        if (hit != null) return hit;
        float[] packed = SliceDraw.render(paper, slice, scale);
        cache.put(slice, packed);
        while (cache.size() > CACHE) {
            Integer eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
        }
        return packed;
    }

    public static void close() {
        cache.clear();
        paper = null;
    }

    private static byte[] readFile(File file) throws IOException {
        byte[] buf = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) throw new IOException("short read");
                read += n;
            }
        }
        return buf;
    }
}
