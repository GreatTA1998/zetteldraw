package com.zetteldraw.poc;

import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Desktop retained-heap probe. Does not change Boox sources. */
public final class HeapProbe {
    private HeapProbe() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("usage: HeapProbe <file.zdl>");
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        settle();
        long base = used(mem);
        byte[] bytes = Files.readAllBytes(Path.of(args[0]));
        settle();
        long afterRead = used(mem);
        Peak peak = new Peak();
        peak.start();
        long peakRead = afterRead;
        NotebookPaper paper = NotebookPaper.replay(bytes);
        peak.mark();
        long peakReplay = peak.seen;
        peak.stop();
        settle();
        long afterReplay = used(mem);
        List<InkRenderer.InkStroke> page = paper.touching(0);
        int pagePoints = 0;
        for (InkRenderer.InkStroke stroke : page) pagePoints += stroke.points.size();
        int allPoints = 0;
        for (InkRenderer.InkStroke stroke : paper.strokes()) allPoints += stroke.points.size();
        settle();
        long afterTouch = used(mem);
        System.out.print(
                "file_bytes=" + bytes.length
                        + "\nslices=" + paper.sliceCount()
                        + "\nstrokes=" + paper.strokes().size()
                        + "\npoints=" + allPoints
                        + "\npage1_strokes=" + page.size()
                        + "\npage1_points=" + pagePoints
                        + "\nheap_base=" + base
                        + "\nheap_after_read=" + afterRead
                        + "\nheap_after_replay=" + afterReplay
                        + "\nheap_after_touching=" + afterTouch
                        + "\nretained_read=" + (afterRead - base)
                        + "\nretained_replay=" + (afterReplay - base)
                        + "\nretained_touching_delta=" + (afterTouch - afterReplay)
                        + "\npeak_during_read=" + peakRead
                        + "\npeak_during_replay=" + peakReplay
                        + "\n");
    }

    /** Samples used heap while replay runs. Not a substitute for retained. */
    private static final class Peak {
        volatile long seen;
        volatile boolean run;
        Thread thread;

        void start() {
            seen = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            run = true;
            thread = new Thread(() -> {
                MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
                while (run) {
                    long now = mem.getHeapMemoryUsage().getUsed();
                    if (now > seen) seen = now;
                }
            }, "heap-peak");
            thread.setDaemon(true);
            thread.start();
        }

        void mark() {
            long now = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            if (now > seen) seen = now;
        }

        void stop() throws InterruptedException {
            run = false;
            thread.join();
            mark();
        }
    }

    private static long used(MemoryMXBean mem) {
        return mem.getHeapMemoryUsage().getUsed();
    }

    private static void settle() throws InterruptedException {
        for (int i = 0; i < 4; i++) {
            System.gc();
            Thread.sleep(50);
        }
    }
}
