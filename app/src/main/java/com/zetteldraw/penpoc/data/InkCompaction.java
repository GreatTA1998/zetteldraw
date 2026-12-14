package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.LaunchLog;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/**
 * Settings → Compact: stream each log into a sidecar (no Ready-fat + compacted
 * dual heap mirrors), prove a fixed point by digest re-encode, then swap on the
 * writer only when the result is shorter and the live log still matches the snapshot.
 */
public final class InkCompaction {
    private static final OutputStream DISCARD = new OutputStream() {
        @Override public void write(int b) {
        }

        @Override public void write(byte[] b, int off, int len) {
        }
    };

    public static final class Report {
        public long before;
        public long after;
        public int compacted;
        public int total;
        public final List<String> problems = new ArrayList<>();
    }

    private final InkSheetStore sheets;
    private final InkFileStore ink;
    private final Executor writer;
    private final Consumer<String> progress;

    InkCompaction(InkSheetStore sheets, InkFileStore ink, Executor writer, Consumer<String> progress) {
        this.sheets = sheets;
        this.ink = ink;
        this.writer = writer;
        this.progress = progress;
    }

    Report run(Map<String, String> labels) {
        Report report = new Report();
        report.total = labels.size();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            try {
                compactOne(entry.getKey(), entry.getValue(), report);
            } catch (IOException | RuntimeException e) {
                LaunchLog.mark("compact " + entry.getKey() + " failed: " + e);
                report.problems.add(entry.getValue() + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        return report;
    }

    private void compactOne(String sheetId, String label, Report report) throws IOException {
        progress.accept(compacting(label));
        InkSheetStore.CompactStaging staged = sheets.stageCompacted(sheetId);
        if (staged == null) {
            report.problems.add(label + ": busy (Move or delete in flight)");
            return;
        }
        File sidecar = staged.staged();
        try {
            NotebookPaper check = proveFixedPoint(sidecar, staged);
            // The sidecar that passed the fixed point must still be those bytes.
            // No upload sits between the proof and the swap.
            if (!staged.sha256().equals(InkFileStore.sha256File(sidecar))) {
                throw new IOException("sidecar changed before swap");
            }
            report.before += staged.from().length();
            boolean shorter = staged.length() < staged.from().length();
            boolean swapped = shorter && swapOnWriter(sheetId, staged.from(), sidecar,
                    staged.from().open() ? null : check);
            report.after += swapped ? staged.length() : staged.from().length();
            if (swapped) {
                report.compacted++;
            } else if (shorter) {
                report.problems.add(label + ": changed while compacting — not compacted");
            }
            LaunchLog.mark("compact " + sheetId + " " + staged.from().length() + "→" + staged.length()
                    + (swapped ? " swapped" : " kept"));
        } finally {
            ink.discard(sidecar);
        }
    }

    /** Replay once; digest-re-encode must match sha and structure (no second compacted array). */
    private static NotebookPaper proveFixedPoint(File sidecar, InkSheetStore.CompactStaging staged)
            throws IOException {
        NotebookPaper check = NotebookPaper.replay(Files.readAllBytes(sidecar.toPath()));
        if (check.sliceCount() != staged.slices() || check.strokes().size() != staged.strokes()
                || check.lastInkedSlice() != staged.lastInked()) {
            throw new IOException("compacted log did not replay to the same ink");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            check.writeCompacted(new DigestOutputStream(DISCARD, digest));
            if (!InkFileStore.toHex(digest.digest()).equals(staged.sha256())) {
                throw new IOException("compacted log did not replay to the same ink");
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return check;
    }

    public static String compacting(String label) {
        return "Compacting " + label + "…";
    }

    public static String mb(long bytes) {
        double mb = bytes / 1_000_000.0;
        return String.format(Locale.US, mb >= 10 ? "%.0f MB" : "%.1f MB", mb);
    }

    private boolean swapOnWriter(String sheetId, InkSheetStore.LogId from, File staged,
                                 NotebookPaper compactedPaper) throws IOException {
        FutureTask<Boolean> swap = new FutureTask<>(
                () -> sheets.swapCompactedLog(sheetId, from, staged, compactedPaper));
        writer.execute(swap);
        try {
            return swap.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while swapping " + sheetId, e);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        }
    }
}
