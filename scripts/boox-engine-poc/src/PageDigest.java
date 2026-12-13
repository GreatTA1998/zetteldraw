package com.zetteldraw.poc;

import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;

/**
 * Page-1 digest of a Ready .zdl, using the Boox NotebookPaper replay.
 * Hash covers slice id, then each stroke on slice 0 in touching() order:
 * id, point count, then x/y/pressure bits.
 */
public final class PageDigest {
    private PageDigest() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: PageDigest <file.zdl>");
        }
        System.out.print(digestPath(args[0]));
    }

    public static String digestPath(String path) {
        try {
            long t0 = System.nanoTime();
            byte[] bytes = Files.readAllBytes(Path.of(path));
            long readNs = System.nanoTime() - t0;
            return digest(bytes, readNs);
        } catch (Throwable error) {
            StringBuilder out = new StringBuilder("ERROR ").append(error.getClass().getName())
                    .append(": ").append(error.getMessage()).append('\n');
            for (StackTraceElement frame : error.getStackTrace()) {
                out.append(frame).append('\n');
                if (out.length() > 4000) break;
            }
            return out.toString();
        }
    }

    public static String digest(byte[] bytes, long readNs) throws Exception {
        long t0 = System.nanoTime();
        NotebookPaper paper = NotebookPaper.replay(bytes);
        long replayNs = System.nanoTime() - t0;
        return digestPaper(paper, bytes.length, readNs, replayNs);
    }

    /** Hash an already replayed paper. Does not replay again. */
    public static String digestPaper(NotebookPaper paper, int byteCount, long readNs, long replayNs) throws Exception {
        if (paper.sliceCount() < 1) {
            throw new IllegalStateException("log has no pages");
        }
        List<InkRenderer.InkStroke> strokes = paper.touching(0);
        int points = 0;
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(paper.sliceId(0).getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        for (InkRenderer.InkStroke stroke : strokes) {
            sha.update(stroke.id.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) 0);
            sha.update(intBytes(stroke.points.size()));
            points += stroke.points.size();
            for (var point : stroke.points) {
                sha.update(intBytes(Float.floatToIntBits(point.x)));
                sha.update(intBytes(Float.floatToIntBits(point.y)));
                sha.update(intBytes(Float.floatToIntBits(point.pressure)));
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16));
            hex.append(Character.forDigit(b & 0xf, 16));
        }
        return "bytes=" + byteCount
                + "\nslices=" + paper.sliceCount()
                + "\nstrokes=" + paper.strokes().size()
                + "\npage1_id=" + paper.sliceId(0)
                + "\npage1_strokes=" + strokes.size()
                + "\npage1_points=" + points
                + "\npage1_sha256=" + hex
                + "\nread_ms=" + (readNs / 1_000_000.0)
                + "\nreplay_ms=" + (replayNs / 1_000_000.0)
                + "\n";
    }

    private static byte[] intBytes(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }
}
