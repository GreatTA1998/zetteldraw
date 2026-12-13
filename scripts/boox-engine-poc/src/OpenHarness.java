package com.zetteldraw.poc;

import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.List;

/**
 * Desktop stand-in for the Boox open path. One file read, one replay, then
 * three page buffers like PageInkView's bitmap cache. Does not edit app/.
 */
public final class OpenHarness {
    private OpenHarness() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("usage: OpenHarness <file.zdl>");
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        settle();
        long base = used(mem);
        byte[] bytes = readFile(new File(args[0]));
        settle();
        long afterRead = used(mem);
        NotebookPaper paper = NotebookPaper.replay(bytes);
        settle();
        long afterReplay = used(mem);
        int pages = Math.min(3, paper.sliceCount());
        long argb = 0;
        int strokes = 0;
        int[][] cache = new int[pages][];
        for (int i = 0; i < pages; i++) {
            List<InkRenderer.InkStroke> touching = paper.touching(i);
            strokes += touching.size();
            int height = paper.heightAt(i);
            argb += (long) paper.pageWidth * height * 4;
            // Same residency as a cached page bitmap: one ARGB buffer per visible slice.
            cache[i] = new int[paper.pageWidth * height];
        }
        settle();
        long afterPaint = used(mem);
        if (cache.length != pages) throw new IllegalStateException("page cache");
        int allPoints = 0;
        for (InkRenderer.InkStroke stroke : paper.strokes()) allPoints += stroke.points.size();
        System.out.print(
                "file_bytes=" + bytes.length
                        + "\nslices=" + paper.sliceCount()
                        + "\nstrokes=" + paper.strokes().size()
                        + "\npoints=" + allPoints
                        + "\npainted_pages=" + pages
                        + "\npainted_strokes=" + strokes
                        + "\npage_argb_bytes=" + argb
                        + "\nheap_base=" + base
                        + "\nretained_read=" + (afterRead - base)
                        + "\nretained_replay=" + (afterReplay - base)
                        + "\nretained_replay_and_3_pages=" + (afterPaint - base)
                        + "\nmax_heap=" + Runtime.getRuntime().maxMemory()
                        + "\n");
    }

    /** Same allocation as InkFileStore.readFile: one array of the file length. */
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

    private static long used(MemoryMXBean mem) {
        return mem.getHeapMemoryUsage().getUsed();
    }

    private static void settle() throws InterruptedException {
        for (int i = 0; i < 4; i++) {
            System.gc();
            Thread.sleep(40);
        }
    }
}
