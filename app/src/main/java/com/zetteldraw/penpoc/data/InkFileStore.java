package com.zetteldraw.penpoc.data;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * App-private Ready ink files: {@code <dir>/<sheetId>.zdl}.
 * Writing is split so the slow half can run without the repository lock:
 * {@link #stage} + {@link #commitTo}.
 */
public class InkFileStore {
    private final File dir;

    public InkFileStore(File dir) {
        this.dir = dir;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    /** Notebook ink log ({@code .zdl}) — Ready SoT. */
    public File logFile(String sheetId) {
        return new File(dir, sheetId + ".zdl");
    }

    /** Writes and fsyncs {@code <id>.<tag>.tmp}; nothing is visible until {@link #commitTo}. */
    public File stage(String id, String tag, byte[] bytes) throws IOException {
        File tmp = new File(dir, id + "." + tag + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        return tmp;
    }

    /** Stream-write a sidecar; hash from disk — never a second full-body heap array. */
    public Staged stageDigested(String id, String tag, StreamWriter writer) throws IOException {
        File tmp = new File(dir, id + "." + tag + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            writer.writeTo(out);
            out.getFD().sync();
        }
        return new Staged(tmp, sha256File(tmp), fitLength(tmp));
    }

    public interface StreamWriter {
        void writeTo(OutputStream out) throws IOException;
    }

    public record Staged(File file, String sha256, int length) {
    }

    public void commitTo(File staged, File target) throws IOException {
        if (!staged.renameTo(target)) {
            throw new IOException("rename failed for " + target);
        }
    }

    /** Appends to the log. Does not rewrite the bytes already in the file. */
    public void appendLog(String sheetId, byte[] suffix) throws IOException {
        if (suffix == null || suffix.length == 0) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(logFile(sheetId), true)) {
            out.write(suffix);
            out.getFD().sync();
        }
    }

    /** Cut the log back to its first {@code length} bytes (undo an append), streamed and staged. */
    public void truncateLog(String sheetId, long length) throws IOException {
        File log = logFile(sheetId);
        Staged staged = stageDigested(sheetId, "cut", out -> {
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new FileInputStream(log)) {
                for (long left = length; left > 0; ) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) {
                        throw new IOException("log shorter than " + length);
                    }
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
        });
        commitTo(staged.file(), log);
    }

    public void writeLog(String sheetId, byte[] bytes) throws IOException {
        commitTo(stage(sheetId, "zdl", bytes), logFile(sheetId));
    }

    public byte[] readLog(String sheetId) throws IOException {
        return readFile(logFile(sheetId));
    }

    /**
     * True when the log's bytes contain {@code text} (a page id) — streamed,
     * nothing kept, so asking every closed notebook costs no heap.
     */
    public boolean logMentions(String sheetId, String text) throws IOException {
        File log = logFile(sheetId);
        if (!log.isFile()) {
            return false;
        }
        byte[] buf = new byte[64 * 1024];
        int carry = 0;
        try (InputStream in = new FileInputStream(log)) {
            for (int n; (n = in.read(buf, carry, buf.length - carry)) > 0; ) {
                int end = carry + n;
                if (new String(buf, 0, end, StandardCharsets.ISO_8859_1).contains(text)) {
                    return true;
                }
                carry = Math.min(text.length() - 1, end);
                System.arraycopy(buf, end - carry, buf, 0, carry);
            }
        }
        return false;
    }

    /** This sheet's quarantined logs ({@link #quarantineLog} / {@link #quarantineCopy}), newest first. */
    public File[] quarantined(String sheetId) {
        File[] parked = dir.listFiles((d, name) -> name.startsWith(sheetId + ".zdl.corrupt."));
        if (parked == null) {
            return new File[0];
        }
        Arrays.sort(parked, (a, b) -> b.getName().compareTo(a.getName()));
        return parked;
    }

    /**
     * Moves a bad {@code .zdl} aside so open can heal without deleting ink.
     * Returns the quarantine path, or null when there was nothing to move.
     */
    public File quarantineLog(String sheetId) {
        File log = logFile(sheetId);
        if (!log.isFile()) {
            return null;
        }
        File dest = new File(dir, sheetId + ".zdl.corrupt." + System.currentTimeMillis());
        if (!log.renameTo(dest)) {
            return null;
        }
        return dest;
    }

    /**
     * Copies current bytes aside before an in-place heal rewrite (keeps the
     * preimage without removing the live {@code .zdl}).
     */
    public File quarantineCopy(String sheetId, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        File dest = new File(dir, sheetId + ".zdl.corrupt." + System.currentTimeMillis());
        try {
            commitTo(stage(sheetId, "corrupt", bytes), dest);
            return dest;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            return null;
        }
    }

    public void discard(File staged) {
        if (staged != null) {
            //noinspection ResultOfMethodCallIgnored
            staged.delete();
        }
    }

    /** Null when missing. */
    static byte[] readFile(File file) throws IOException {
        if (!file.exists()) {
            return null;
        }
        byte[] buf = new byte[fitLength(file)];
        try (FileInputStream in = new FileInputStream(file)) {
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) {
                    throw new IOException("short read " + file);
                }
                read += n;
            }
        }
        return buf;
    }

    private static int fitLength(File file) throws IOException {
        long length = file.length();
        if (length < 0 || length > Integer.MAX_VALUE) throw new IOException("ink file too large " + file);
        return (int) length;
    }

    public static String sha256(byte[] bytes) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Stream a file through SHA-256 without loading it into a byte[]. */
    public static String sha256File(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new DigestInputStream(new FileInputStream(file), digest)) {
                while (in.read(buf) >= 0) { /* DigestInputStream updates digest */ }
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Copy {@code file} to {@code out} while hashing; returns sha256 hex. */
    public static String copyAndSha256(File file, OutputStream out) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = new FileInputStream(file)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Hex of a raw digest (package — Compact fixed-point). */
    static String toHex(byte[] digest) {
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            hex.append(Character.forDigit((b >> 4) & 0xf, 16));
            hex.append(Character.forDigit(b & 0xf, 16));
        }
        return hex.toString();
    }
}
