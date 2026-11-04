package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.LaunchLog;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

/**
 * Settings → Compact &amp; back-up to cloud. One pass over every live ink log:
 * <ol>
 *   <li>snapshot the log (Ready paper when open, else disk);</li>
 *   <li>replay it and re-encode as header + one APPEND per live stroke
 *       ({@link NotebookPaper#compactedBytes}) — in memory, into a sidecar
 *       {@code <id>.compact.tmp}; the live {@code .zdl} is not touched;</li>
 *   <li>prove the sidecar is the same ink: it replays whole and re-encodes to
 *       itself, with the same slice and stroke counts;</li>
 *   <li>upload the sidecar under its sha256; re-hash the sidecar file after the
 *       upload so the bytes about to go live are the bytes the cloud holds;</li>
 *   <li>swap, on the ink-writer thread under the repository lock, only if the
 *       live log is still byte-identical to the snapshot
 *       ({@link InkSheetStore#swapCompactedLog}).</li>
 * </ol>
 * Any failure or doubt before the swap discards the sidecar and leaves that
 * notebook exactly as it was; the cloud copy (if uploaded) stays as a backup.
 * The swap only happens when the compacted log is shorter — a backup is still
 * uploaded when it is not.
 */
public final class InkCompaction {
    /** Stores {@code bytes} (whose sha256 is {@code sha256}) under {@code name}; throws on any doubt. */
    public interface Uploader {
        void upload(String name, byte[] bytes, String sha256) throws IOException;
    }

    /** Before → after bytes over every backed-up log, and what went wrong. */
    public static final class Report {
        public long before;
        public long after;
        public int backedUp;
        public int total;
        /** "label: reason" per notebook that was not backed up or not swapped. */
        public final List<String> problems = new ArrayList<>();
        /** {@code sheetId -> {label, bytes, sha256}} of every backed-up log; uploaded as the run manifest. */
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

    /** @param labels sheet id → notebook title shown in progress / problems; {@code prefix} is the cloud folder. */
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
        progress.accept("Compacting " + label + "…");
        InkSheetStore.LogSnapshot snapshot = sheets.snapshotLog(sheetId);
        if (snapshot == null) {
            report.problems.add(label + ": busy (Move or delete in flight)");
            return;
        }
        InkSheetStore.LogId from = snapshot.id();
        // Only the sidecar and the id survive this block: a Scratchpad log is ~50 MB a copy.
        NotebookPaper paper = NotebookPaper.replay(snapshot.bytes());
        snapshot = null;
        if (!paper.logIs(from.length(), from.sha256())) {
            report.problems.add(label + ": log has a damaged tail; open it once to heal, then retry");
            return;
        }
        byte[] compacted = paper.compactedBytes();
        int slices = paper.sliceCount();
        int strokes = paper.strokes().size();
        int lastInked = paper.lastInkedSlice();
        paper = null;
        NotebookPaper check = NotebookPaper.replay(compacted);
        if (!Arrays.equals(check.compactedBytes(), compacted) || check.sliceCount() != slices
                || check.strokes().size() != strokes || check.lastInkedSlice() != lastInked) {
            throw new IOException("compacted log did not replay to the same ink");
        }
        String sha = InkFileStore.sha256(compacted);
        File staged = ink.stage(sheetId, "compact", compacted);
        try {
            progress.accept("Uploading " + label + " (" + mb(compacted.length) + ")…");
            uploader.upload(prefix + "/" + sheetId + "-" + sha + ".zdl", compacted, sha);
            if (!sha.equals(InkFileStore.sha256File(staged))) {
                throw new IOException("sidecar changed during upload");
            }
            report.manifest.put(sheetId, new JSONObject()
                    .put("label", label).put("bytes", compacted.length).put("sha256", sha));
            report.backedUp++;
            report.before += from.length();
            boolean shorter = compacted.length < from.length();
            boolean swapped = shorter && swapOnWriter(sheetId, from, staged, compacted, from.open() ? null : check);
            report.after += swapped ? compacted.length : from.length();
            if (shorter && !swapped) {
                report.problems.add(label + ": changed while compacting — backed up, not compacted");
            }
            LaunchLog.mark("compact " + sheetId + " " + from.length() + "→" + compacted.length
                    + (swapped ? " swapped" : " kept"));
        } finally {
            ink.discard(staged);
        }
    }

    /** "49 MB" / "2.3 MB" — the user-facing size unit for the metrics line (decimal MB, like file managers). */
    public static String mb(long bytes) {
        double mb = bytes / 1_000_000.0;
        return String.format(Locale.US, mb >= 10 ? "%.0f MB" : "%.1f MB", mb);
    }

    /** The swap runs where every other ink write runs, so no flush can interleave with the rename. */
    private boolean swapOnWriter(String sheetId, InkSheetStore.LogId from, File staged,
                                 byte[] compacted, NotebookPaper compactedPaper) throws IOException {
        FutureTask<Boolean> swap = new FutureTask<>(
                () -> sheets.swapCompactedLog(sheetId, from, staged, compacted, compactedPaper));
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
