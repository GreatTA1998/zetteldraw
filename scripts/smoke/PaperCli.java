package com.zetteldraw.penpoc;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.data.NotebookPaper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

/** Smoke helper. The Boox paper is the log reader and writer. */
public final class PaperCli {
    public static void main(String[] args) throws Exception {
        String op = args[0];
        if ("empty".equals(op)) {
            Files.write(Path.of(args[1]), NotebookPaper.empty(Integer.parseInt(args[2]), Integer.parseInt(args[3])).bytes());
            return;
        }
        if ("blank".equals(op)) {
            NotebookPaper paper = NotebookPaper.replay(Files.readAllBytes(Path.of(args[1])));
            paper.appendBlankPage();
            Files.write(Path.of(args[2]), paper.bytes());
            return;
        }
        NotebookPaper paper = NotebookPaper.replay(Files.readAllBytes(Path.of(args[1])));
        if ("ids".equals(op)) {
            for (int i = 0; i < paper.sliceCount(); i++) System.out.println(paper.sliceId(i));
            return;
        }
        if ("size".equals(op)) {
            System.out.println(paper.pageWidth + " " + paper.sliceHeight);
            return;
        }
        if ("pages".equals(op)) {
            int want = Integer.parseInt(args[2]);
            while (paper.sliceCount() < want) paper.appendBlankPage();
            int last = paper.sliceCount() - 1;
            float y = paper.origin(last) + 80f;
            ArrayList<TouchPoint> points = new ArrayList<>();
            points.add(new TouchPoint(40, y, 0.5f, 1f, 0, 0, 1));
            points.add(new TouchPoint(180, y + 40f, 0.7f, 1f, 0, 0, 2));
            paper.appendStroke(InkRenderer.strokeWithWidths("smoke-later-page", points, new float[] {5.91f, 5.91f}, 0xff000000));
            Files.write(Path.of(args[3]), paper.bytes());
            return;
        }
        if ("draw".equals(op)) {
            int slice = index(paper, args[2]);
            if (slice < 0) throw new IllegalArgumentException(args[2]);
            float y = paper.origin(slice) + 90f;
            ArrayList<TouchPoint> points = new ArrayList<>();
            points.add(new TouchPoint(48, y, 0.5f, 1f, 0, 0, 1));
            points.add(new TouchPoint(240, y + 70f, 0.5f, 1f, 0, 0, 2));
            paper.appendStroke(InkRenderer.strokeOwning(args[3], points));
            Files.write(Path.of(args[4]), paper.bytes());
            return;
        }
        if ("has".equals(op)) {
            int slice = index(paper, args[2]);
            if (slice < 0) {
                System.out.println("0");
                return;
            }
            for (InkRenderer.InkStroke stroke : paper.touching(slice)) {
                if (args[3].equals(stroke.id)) {
                    System.out.println("1");
                    return;
                }
            }
            System.out.println("0");
            return;
        }
        if ("seed".equals(op)) {
            ArrayList<TouchPoint> points = new ArrayList<>();
            points.add(new TouchPoint(40, 80, 0.5f, 1f, 0, 0, 1));
            points.add(new TouchPoint(180, 120, 0.7f, 1f, 0, 0, 2));
            paper.appendStroke(InkRenderer.strokeWithWidths("smoke-stroke", points, new float[] {5.91f, 5.91f}, 0xff000000));
            Files.write(Path.of(args[2]), paper.bytes());
            return;
        }
        if ("strokes".equals(op)) {
            int slice = index(paper, args[2]);
            System.out.println(slice < 0 ? 0 : paper.touching(slice).size());
            return;
        }
        if ("digest".equals(op)) {
            java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < paper.sliceCount(); i++) {
                sha.update(paper.sliceId(i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                for (com.zetteldraw.penpoc.InkRenderer.InkStroke stroke : paper.touching(i)) {
                    sha.update(stroke.id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    for (var point : stroke.points) {
                        sha.update(java.nio.ByteBuffer.allocate(12).putFloat(point.x).putFloat(point.y).putFloat(point.pressure).array());
                    }
                }
                byte[] hash = sha.digest();
                StringBuilder hex = new StringBuilder();
                for (byte b : hash) hex.append(String.format("%02x", b));
                System.out.println(paper.sliceId(i) + " " + paper.touching(i).size() + " " + hex);
                sha.reset();
            }
            return;
        }
        if ("delete".equals(op)) {
            paper.tearDelete(index(paper, args[2]));
            Files.write(Path.of(args[3]), paper.bytes());
            return;
        }
        if ("reorder".equals(op)) {
            int slice = index(paper, args[2]);
            String before = args[3];
            if (before.isEmpty()) paper.tearMoveAfter(slice, paper, paper.sliceCount() - 1);
            else paper.tearMoveBefore(slice, paper, index(paper, before));
            Files.write(Path.of(args[4]), paper.bytes());
            return;
        }
        if ("move".equals(op)) {
            NotebookPaper dest = NotebookPaper.replay(Files.readAllBytes(Path.of(args[2])));
            int slice = index(paper, args[3]);
            paper.tearMoveAfter(slice, dest, dest.sliceCount() - 1);
            Files.write(Path.of(args[4]), paper.bytes());
            Files.write(Path.of(args[5]), dest.bytes());
            return;
        }
        throw new IllegalArgumentException(op);
    }

    private static int index(NotebookPaper paper, String id) {
        for (int i = 0; i < paper.sliceCount(); i++) if (id.equals(paper.sliceId(i))) return i;
        return -1;
    }
}
