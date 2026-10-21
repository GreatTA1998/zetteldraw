package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Synthetic Scratchpad-shaped logs + optional {@code -Dzdl.path=} / {@code -Dzdl.dir=}
 * for a real device dump. Prints numbers-first reports to stdout.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ZdlCompactionMeasureTest {
    private static final int PAGE = 1420;

    private static TouchPoint point(float x, float y) {
        return new TouchPoint(x, y, 0.5f, 1f, 0, 0, 1_000L);
    }

    private static InkRenderer.InkStroke line(String id, float x, float y0, float y1, int points) {
        ArrayList<TouchPoint> pts = new ArrayList<>(points);
        for (int i = 0; i < points; i++) {
            float t = points == 1 ? 0f : i / (float) (points - 1);
            pts.add(point(x, y0 + (y1 - y0) * t));
        }
        return InkRenderer.strokeFrom(id == null ? UUID.randomUUID().toString() : id, pts);
    }

    @Test
    public void measureSyntheticAndOptionalDeviceDumps() throws Exception {
        File outDir = new File("build/zdl-measure");
        assertTrue(outDir.mkdirs() || outDir.isDirectory());

        List<Path> samples = new ArrayList<>();
        samples.add(writeSample(outDir, "synth-clean.zdl", cleanPad()));
        samples.add(writeSample(outDir, "synth-erase-heavy.zdl", eraseHeavyPad()));
        samples.add(writeSample(outDir, "synth-lasso-churn.zdl", lassoChurnPad()));
        samples.add(writeSample(outDir, "synth-mixed-churn.zdl", mixedChurnPad()));

        String pathProp = firstNonBlank(System.getProperty("zdl.path"), System.getenv("ZDL_PATH"));
        if (pathProp != null) {
            samples.add(Path.of(pathProp.trim()));
        }
        String dirProp = firstNonBlank(System.getProperty("zdl.dir"), System.getenv("ZDL_DIR"));
        if (dirProp != null) {
            try (var stream = Files.list(Path.of(dirProp.trim()))) {
                stream.filter(p -> p.getFileName().toString().endsWith(".zdl"))
                        .sorted()
                        .forEach(samples::add);
            }
        }

        StringBuilder all = new StringBuilder();
        for (Path sample : samples) {
            ZdlCompactionMeasure.Report report = ZdlCompactionMeasure.measure(sample);
            String pretty = report.toPrettyString();
            System.out.print(pretty);
            all.append(pretty).append('\n');
            Files.write(
                    outDir.toPath().resolve(sample.getFileName() + ".measure.txt"),
                    pretty.getBytes(StandardCharsets.UTF_8));

            assertTrue(report.fileBytes >= report.compactedBytes);
            assertTrue(report.liveStrokes >= 0);
            assertTrue(report.sliceHeight > 0);
            if (sample.getFileName().toString().startsWith("synth-")) {
                assertEquals(PAGE, report.sliceHeight);
            }
        }

        ZdlCompactionMeasure.Report erase = ZdlCompactionMeasure.measure(
                outDir.toPath().resolve("synth-erase-heavy.zdl"));
        assertTrue("erase-heavy should show material dead APPENDs", erase.deadAppendOps > 0);
        assertTrue(
                "erase-heavy compaction upside should be >25%",
                erase.byteSavingsFraction() > 0.25d);

        ZdlCompactionMeasure.Report clean = ZdlCompactionMeasure.measure(
                outDir.toPath().resolve("synth-clean.zdl"));
        assertTrue(
                "clean pad should compact little (mostly live APPENDs)",
                clean.byteSavingsFraction() < 0.15d);

        String pathForTiming = firstNonBlank(System.getProperty("zdl.path"), System.getenv("ZDL_PATH"));
        if (pathForTiming != null) {
            byte[] fat = Files.readAllBytes(Path.of(pathForTiming.trim()));
            ZdlCompactionMeasure.PhaseTiming timing =
                    ZdlCompactionMeasure.timePhases(Path.of(pathForTiming.trim()).getFileName().toString(), fat, 1, 3);
            String timingText = timing.toPrettyString();
            System.out.print(timingText);
            all.append(timingText).append('\n');
            Files.write(
                    outDir.toPath().resolve("timing.txt"),
                    timingText.getBytes(StandardCharsets.UTF_8));
        }

        Files.write(
                outDir.toPath().resolve("summary.txt"),
                all.toString().getBytes(StandardCharsets.UTF_8));
        System.out.printf(
                Locale.US,
                "Scratchpad id (adb target): %s.zdl%n",
                NotebookPaper.SCRATCHPAD_ID);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }

    private static Path writeSample(File dir, String name, NotebookPaper paper) throws Exception {
        Path path = dir.toPath().resolve(name);
        Files.write(path, paper.bytes());
        return path;
    }

    /** Dense ink, no erase — compaction upside ≈ EXTEND/header noise only. */
    private static NotebookPaper cleanPad() {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        for (int i = 0; i < 40; i++) {
            float y0 = 40f + i * 80f;
            paper.appendStroke(line(null, 20f + (i % 7), y0, y0 + 50f, 24));
        }
        return paper;
    }

    /** Draw then erase most strokes — classic dead-APPEND bloat. */
    private static NotebookPaper eraseHeavyPad() {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            float y0 = 30f + i * 40f;
            InkRenderer.InkStroke s = line(null, 10f + (i % 5), y0, y0 + 35f, 32);
            paper.appendStroke(s);
            ids.add(s.id);
        }
        // Erase 70 of 80 — DELETE ops + dead APPEND payloads remain in the log.
        paper.deleteIds(ids.subList(0, 70));
        return paper;
    }

    /** Many lasso TRANSLATEs on the same strokes (undo/redo-ish churn). */
    private static NotebookPaper lassoChurnPad() {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            float y0 = 50f + i * 60f;
            InkRenderer.InkStroke s = line(null, 30f, y0, y0 + 40f, 20);
            paper.appendStroke(s);
            ids.add(s.id);
        }
        for (int round = 0; round < 12; round++) {
            paper.translate(ids, 3f, -2f);
            paper.translate(ids, -3f, 2f);
        }
        return paper;
    }

    /** Mix of extend, erase, translate — closer to a lived-in Scratchpad. */
    private static NotebookPaper mixedChurnPad() {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        ArrayList<String> keep = new ArrayList<>();
        ArrayList<String> kill = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            float y0 = 20f + i * 90f;
            InkRenderer.InkStroke s = line(null, 15f + (i % 9), y0, y0 + 55f, 28);
            paper.appendStroke(s);
            if (i % 3 == 0) {
                kill.add(s.id);
            } else {
                keep.add(s.id);
            }
        }
        paper.deleteIds(kill);
        for (int round = 0; round < 6; round++) {
            paper.translate(keep.subList(0, Math.min(10, keep.size())), 4f, 1f);
        }
        return paper;
    }
}
