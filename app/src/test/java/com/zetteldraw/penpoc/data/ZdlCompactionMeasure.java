package com.zetteldraw.penpoc.data;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline same-model probe for append-only {@code .zdl} bloat.
 *
 * <p>Replays via {@link NotebookPaper#replay} (the ensure/open path), then
 * estimates compacted size as {@link NotebookPaper#compactedLogBytes()} —
 * header + one APPEND per live stroke.
 *
 * <p>Dead APPEND = an APPEND whose stroke id is absent after full replay
 * (erased via DELETE, or wholly removed by TEAR). Compaction also drops
 * DELETE / TRANSLATE / TEAR / EXTEND records (EXTEND lands in the header).
 */
public final class ZdlCompactionMeasure {
    private static final byte[] MAGIC = {'Z', 'D', 'L'};
    private static final int OP_APPEND = 1;
    private static final int OP_DELETE = 2;
    private static final int OP_TRANSLATE = 3;
    private static final int OP_TEAR = 4;
    private static final int OP_EXTEND = 5;

    public static final class Report {
        public final String label;
        public final long fileBytes;
        public final int headerBytes;
        public final int sliceCount;
        public final int sliceHeight;
        public final int liveStrokes;
        public final int appendOps;
        public final int deleteOps;
        public final int translateOps;
        public final int tearOps;
        public final int extendOps;
        public final int otherOps;
        public final int totalOps;
        public final int deadAppendOps;
        public final long appendBytes;
        public final long deleteBytes;
        public final long translateBytes;
        public final long tearBytes;
        public final long extendBytes;
        public final long deadAppendBytes;
        public final long compactedBytes;
        public final long replayNanos;
        public final long compactNanos;

        Report(
                String label,
                long fileBytes,
                int headerBytes,
                int sliceCount,
                int sliceHeight,
                int liveStrokes,
                int appendOps,
                int deleteOps,
                int translateOps,
                int tearOps,
                int extendOps,
                int otherOps,
                int deadAppendOps,
                long appendBytes,
                long deleteBytes,
                long translateBytes,
                long tearBytes,
                long extendBytes,
                long deadAppendBytes,
                long compactedBytes,
                long replayNanos,
                long compactNanos) {
            this.label = label;
            this.fileBytes = fileBytes;
            this.headerBytes = headerBytes;
            this.sliceCount = sliceCount;
            this.sliceHeight = sliceHeight;
            this.liveStrokes = liveStrokes;
            this.appendOps = appendOps;
            this.deleteOps = deleteOps;
            this.translateOps = translateOps;
            this.tearOps = tearOps;
            this.extendOps = extendOps;
            this.otherOps = otherOps;
            this.totalOps = appendOps + deleteOps + translateOps + tearOps + extendOps + otherOps;
            this.deadAppendOps = deadAppendOps;
            this.appendBytes = appendBytes;
            this.deleteBytes = deleteBytes;
            this.translateBytes = translateBytes;
            this.tearBytes = tearBytes;
            this.extendBytes = extendBytes;
            this.deadAppendBytes = deadAppendBytes;
            this.compactedBytes = compactedBytes;
            this.replayNanos = replayNanos;
            this.compactNanos = compactNanos;
        }

        public double obsoleteOpFraction() {
            if (totalOps == 0) {
                return 0d;
            }
            // Compacted log keeps only live APPEND ops.
            int kept = liveStrokes;
            return Math.max(0d, (totalOps - kept) / (double) totalOps);
        }

        public double byteSavingsFraction() {
            if (fileBytes <= 0) {
                return 0d;
            }
            return Math.max(0d, (fileBytes - compactedBytes) / (double) fileBytes);
        }

        public String toPrettyString() {
            return String.format(
                    Locale.US,
                    "%s\n"
                            + "  fileBytes=%d  compactedBytes=%d  savings=%.1f%%\n"
                            + "  slices=%d  sliceHeight=%d  headerBytes=%d\n"
                            + "  liveStrokes=%d  deadAppendOps=%d (%.1f%% of APPENDs)\n"
                            + "  ops: APPEND=%d DELETE=%d TRANSLATE=%d TEAR=%d EXTEND=%d other=%d total=%d\n"
                            + "  obsoleteOpFraction=%.1f%%\n"
                            + "  opBytes: APPEND=%d DELETE=%d TRANSLATE=%d TEAR=%d EXTEND=%d deadAPPEND=%d\n"
                            + "  replayMs=%.2f  compactEncodeMs=%.2f\n"
                            + "  replayDrivers: I/O+parse all %d bytes; apply %d ops; materialize %d APPEND "
                            + "strokes (incl. %d dead); DELETE/TRANSLATE/TEAR walk live list\n",
                    label,
                    fileBytes,
                    compactedBytes,
                    byteSavingsFraction() * 100d,
                    sliceCount,
                    sliceHeight,
                    headerBytes,
                    liveStrokes,
                    deadAppendOps,
                    appendOps == 0 ? 0d : 100d * deadAppendOps / appendOps,
                    appendOps,
                    deleteOps,
                    translateOps,
                    tearOps,
                    extendOps,
                    otherOps,
                    totalOps,
                    obsoleteOpFraction() * 100d,
                    appendBytes,
                    deleteBytes,
                    translateBytes,
                    tearBytes,
                    extendBytes,
                    deadAppendBytes,
                    replayNanos / 1_000_000d,
                    compactNanos / 1_000_000d,
                    fileBytes,
                    totalOps,
                    appendOps,
                    deadAppendOps);
        }
    }

    public static Report measure(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        return measure(path.getFileName().toString(), bytes);
    }

    public static Report measure(String label, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 12
                || bytes[0] != MAGIC[0] || bytes[1] != MAGIC[1] || bytes[2] != MAGIC[2]) {
            throw new IOException("not a notebook ink log: " + label);
        }
        ByteBuffer scan = ByteBuffer.wrap(bytes);
        scan.position(4);
        int sliceHeight = scan.getInt();
        int sliceCount = scan.getInt();
        for (int i = 0; i < sliceCount; i++) {
            scan.getInt();
            skipId(scan);
        }
        int headerBytes = scan.position();

        int appendOps = 0;
        int deleteOps = 0;
        int translateOps = 0;
        int tearOps = 0;
        int extendOps = 0;
        int otherOps = 0;
        long appendBytes = 0;
        long deleteBytes = 0;
        long translateBytes = 0;
        long tearBytes = 0;
        long extendBytes = 0;
        Map<String, Integer> appendPayloadById = new HashMap<>();

        while (scan.remaining() > 0) {
            if (scan.remaining() < 5) {
                break;
            }
            int op = scan.get() & 0xff;
            int len = scan.getInt();
            if (len < 0 || len > scan.remaining()) {
                break;
            }
            int start = scan.position();
            long recordBytes = 5L + len;
            ByteBuffer payload = ByteBuffer.wrap(bytes, start, len);
            switch (op) {
                case OP_APPEND: {
                    appendOps++;
                    appendBytes += recordBytes;
                    String id = readId(payload);
                    appendPayloadById.put(id, (int) recordBytes);
                    break;
                }
                case OP_DELETE:
                    deleteOps++;
                    deleteBytes += recordBytes;
                    break;
                case OP_TRANSLATE:
                    translateOps++;
                    translateBytes += recordBytes;
                    break;
                case OP_TEAR:
                    tearOps++;
                    tearBytes += recordBytes;
                    break;
                case OP_EXTEND:
                    extendOps++;
                    extendBytes += recordBytes;
                    break;
                default:
                    otherOps++;
                    break;
            }
            scan.position(start + len);
        }

        long t0 = System.nanoTime();
        NotebookPaper paper = NotebookPaper.replay(bytes);
        long replayNanos = System.nanoTime() - t0;

        Set<String> liveIds = paper.strokeIdSet();
        int deadAppendOps = 0;
        long deadAppendBytes = 0;
        for (Map.Entry<String, Integer> e : appendPayloadById.entrySet()) {
            if (!liveIds.contains(e.getKey())) {
                deadAppendOps++;
                deadAppendBytes += e.getValue();
            }
        }

        long t1 = System.nanoTime();
        byte[] compacted = paper.compactedLogBytes();
        long compactNanos = System.nanoTime() - t1;

        return new Report(
                label,
                bytes.length,
                headerBytes,
                paper.sliceCount(),
                paper.sliceHeight,
                paper.strokes().size(),
                appendOps,
                deleteOps,
                translateOps,
                tearOps,
                extendOps,
                otherOps,
                deadAppendOps,
                appendBytes,
                deleteBytes,
                translateBytes,
                tearBytes,
                extendBytes,
                deadAppendBytes,
                compacted.length,
                replayNanos,
                compactNanos);
    }

    private static void skipId(ByteBuffer in) {
        int n = in.getShort() & 0xffff;
        in.position(in.position() + n);
    }

    private static String readId(ByteBuffer in) {
        int n = in.getShort() & 0xffff;
        byte[] raw = new byte[n];
        in.get(raw);
        return new String(raw, StandardCharsets.UTF_8);
    }

    private ZdlCompactionMeasure() {}
}
