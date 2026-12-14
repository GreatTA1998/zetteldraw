package com.zetteldraw.web;

import java.io.IOException;
import java.util.Arrays;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;
import org.teavm.runtime.fs.VirtualFileSystem;

/**
 * java.io.File on the browser's origin-private file system. The worker's
 * {@code zdfs} keeps sync access handles open; {@code flush} returns once the
 * bytes and the path index are durable, which is what FileDescriptor.sync means.
 */
final class OpfsFileSystem implements VirtualFileSystem {
    @Override public String getUserDir() { return "/"; }
    @Override public boolean isWindows() { return false; }
    @Override public String[] getRoots() { return new String[] {"/"}; }

    @Override
    public String canonicalize(String path) {
        StringBuilder out = new StringBuilder();
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                int cut = out.lastIndexOf("/");
                out.setLength(Math.max(cut, 0));
            } else {
                out.append('/').append(part);
            }
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    /** Also for missing paths, as TeaVM's File expects: neither a file nor a directory. */
    @Override
    public VirtualFile getFile(String path) {
        return new Entry(canonicalize(path));
    }

    private static String child(String dir, String name) {
        return dir.equals("/") ? "/" + name : dir + "/" + name;
    }

    private static final class Entry implements VirtualFile {
        private final String path;

        Entry(String path) { this.path = path; }

        @Override public String getName() { return path.substring(path.lastIndexOf('/') + 1); }
        @Override public boolean isDirectory() { return stat(path) == -2; }
        @Override public boolean isFile() { return stat(path) >= 0; }
        @Override public String[] listFiles() {
            String names = list(path);
            return names.isEmpty() ? new String[0] : names.split("\n");
        }
        @Override public boolean createFile(String name) throws IOException {
            if (!create(child(path, name))) throw new IOException("Could not create " + child(path, name));
            return true;
        }
        @Override public boolean createDirectory(String name) { return mkdir(child(path, name)); }
        @Override public boolean delete() { return remove(path); }
        @Override public boolean adopt(VirtualFile file, String name) {
            return file instanceof Entry && rename(((Entry) file).path, child(path, name));
        }
        @Override public boolean canRead() { return true; }
        @Override public boolean canWrite() { return true; }
        @Override public long lastModified() { return 0; }
        @Override public boolean setLastModified(long time) { return false; }
        @Override public boolean setReadOnly(boolean readOnly) { return false; }
        @Override public int length() { return Math.max(stat(path), 0); }

        @Override
        public VirtualFileAccessor createAccessor(boolean read, boolean write, boolean append) {
            if (stat(path) < 0) return null;
            if (write && !append && !read) resize(path, 0);
            return new Accessor(path, append ? stat(path) : 0);
        }
    }

    private static final class Accessor implements VirtualFileAccessor {
        private final String path;
        private int position;

        Accessor(String path, int position) {
            this.path = path;
            this.position = position;
        }

        @Override
        public int read(byte[] buffer, int offset, int limit) {
            byte[] chunk = OpfsFileSystem.read(path, position, limit).copyToJavaArray();
            System.arraycopy(chunk, 0, buffer, offset, chunk.length);
            position += chunk.length;
            return chunk.length;
        }

        @Override
        public void write(byte[] buffer, int offset, int limit) throws IOException {
            byte[] chunk = offset == 0 && limit == buffer.length ? buffer : Arrays.copyOfRange(buffer, offset, offset + limit);
            if (!OpfsFileSystem.write(path, position, Int8Array.copyFromJavaArray(chunk))) {
                throw new IOException("Could not write " + path);
            }
            position += limit;
        }

        @Override public int tell() { return position; }
        @Override public void seek(int target) { position = target; }
        @Override public void skip(int amount) { position += amount; }
        @Override public int size() { return Math.max(stat(path), 0); }
        @Override public void resize(int size) { OpfsFileSystem.resize(path, size); }
        @Override public void close() { }

        @Override
        public void flush() throws IOException {
            if (!OpfsFileSystem.flush(path)) throw new IOException("Could not save " + path + " to browser storage");
        }
    }

    /** File size, -2 for a directory, -1 when nothing is there. */
    @JSBody(params = "path", script = "return zdfs.stat(path);")
    private static native int stat(String path);

    @JSBody(params = "path", script = "return zdfs.list(path);")
    private static native String list(String path);

    @JSBody(params = "path", script = "return zdfs.create(path);")
    private static native boolean create(String path);

    @JSBody(params = "path", script = "return zdfs.mkdir(path);")
    private static native boolean mkdir(String path);

    @JSBody(params = "path", script = "return zdfs.remove(path);")
    private static native boolean remove(String path);

    @JSBody(params = {"from", "to"}, script = "return zdfs.rename(from, to);")
    private static native boolean rename(String from, String to);

    @JSBody(params = {"path", "at", "length"}, script = "return zdfs.read(path, at, length);")
    private static native Int8Array read(String path, int at, int length);

    @JSBody(params = {"path", "at", "bytes"}, script = "return zdfs.write(path, at, bytes);")
    private static native boolean write(String path, int at, Int8Array bytes);

    @JSBody(params = {"path", "size"}, script = "zdfs.resize(path, size);")
    private static native void resize(String path, int size);

    @JSBody(params = "path", script = "return zdfs.flush(path);")
    private static native boolean flush(String path);
}
