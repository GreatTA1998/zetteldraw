package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.LaunchLog;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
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
 * Settings → Compact &amp; back-up: stream each log into a sidecar (no Ready-fat
 * + compacted dual heap mirrors), fixed-point via digest re-encode, upload the
 * file, swap on the writer only when live still matches the snapshot.
 */
public final class InkCompaction {
    private static final OutputStream DISCARD = new OutputStream() {
        @Override public void write(int b) {
        }

        @Override public void write(byte[] b, int off, int len) {
        }
    };

    public interface Uploader {
        void upload(String name, byte[] bytes, String sha256) throws IOException;

        /** Production streams; default loads the file (unit tests). */
        default void uploadFile(String name, File file, String sha256) throws IOException {
            upload(name, Files.readAllBytes(file.toPath()), sha256);
        }
    }

    public static final class Report {
        public long before;
        public long after;
        public int backedUp;
        public int total;
        public final List<String> problems = new ArrayList<>();
        final JSONObject manifest = new JSONObject();
    }

    private final InkSheetStore sheets;
    private final InkFileStore ink;
    private final Executor writer;
    private final Uploader uploader;
    private final Consumer<String> progress;

    InkCompaction(InkSheetStore sheets, InkFileStore ink, Executor writer, Uploader uploader,
                  Consumer<String> progress) {
        this.sheets = sheets;
        this.ink = ink;
        this.writer = writer;
        this.uploader = uploader;
        this.progress = progress;
    }

    Report run(Map<String, String> labels, String prefix) {
        Report report = new Report();
        report.total = labels.size();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            String sheetId = entry.getKey();
            String label = entry.getValue();
            try {
                compactOne(sheetId, label, prefix, report);
            } catch (IOException | RuntimeException | JSONException e) {
                LaunchLog.mark("compact " + sheetId + " failed: " + e);
                report.problems.add(label + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        if (report.backedUp > 0) {
            try {
                byte[] manifest = report.manifest.toString().getBytes(StandardCharsets.UTF_8);
                uploader.upload(prefix + "/manifest.json", manifest, InkFileStore.sha256(manifest));
            } catch (IOException | RuntimeException e) {
                report.problems.add("manifest: " + e.getMessage());
            }
        }
        return report;
    }

    private void compactOne(String sheetId, String label, String prefix, Report report)
            throws IOException, JSONException {
        progress.accept(compacting(label));
        InkSheetStore.CompactStaging staged = sheets.stageCompacted(sheetId);
        if (staged == null) {
            report.problems.add(label + ": busy (Move or delete in flight)");
            return;
        }
        File sidecar = staged.staged();
        try {
            NotebookPaper check = proveFixedPoint(sidecar, staged);
            progress.accept(uploading(label, staged.length()));
            uploader.uploadFile(prefix + "/" + sheetId + "-" + staged.sha256() + ".zdl",
                    sidecar, staged.sha256());
            if (!staged.sha256().equals(InkFileStore.sha256File(sidecar))) {
                throw new IOException("sidecar changed during upload");
            }
            report.manifest.put(sheetId, new JSONObject()
                    .put("label", label).put("bytes", staged.length()).put("sha256", staged.sha256()));
            report.backedUp++;
            report.before += staged.from().length();
            boolean shorter = staged.length() < staged.from().length();
            boolean swapped = shorter && swapOnWriter(sheetId, staged.from(), sidecar,
                    staged.from().open() ? null : check);
            report.after += swapped ? staged.length() : staged.from().length();
            if (shorter && !swapped) {
                report.problems.add(label + ": changed while compacting — backed up, not compacted");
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

    /** Shared Settings progress line — Compact and Prepare upload the same way. */
    public static String compacting(String label) {
        return "Compacting " + label + "…";
    }

    /** Shared Settings progress line — names the notebook, not "ink N of M". */
    public static String uploading(String label, long bytes) {
        return "Uploading " + label + " (" + mb(bytes) + ")…";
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
