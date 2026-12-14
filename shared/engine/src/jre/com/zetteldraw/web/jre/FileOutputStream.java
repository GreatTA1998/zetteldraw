package com.zetteldraw.web.jre;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import org.teavm.runtime.fs.VirtualFile;
import org.teavm.runtime.fs.VirtualFileAccessor;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

/** TeaVM's FileOutputStream plus getFD(), which Boox uses to make appends durable. */
public class FileOutputStream extends OutputStream {
    private VirtualFileAccessor accessor;
    private final byte[] one = new byte[1];

    public FileOutputStream(String path) throws FileNotFoundException { this(new File(path), false); }
    public FileOutputStream(String path, boolean append) throws FileNotFoundException { this(new File(path), append); }
    public FileOutputStream(File file) throws FileNotFoundException { this(file, false); }

    public FileOutputStream(File file, boolean append) throws FileNotFoundException {
        File abs = file.getAbsoluteFile();
        if (abs.getName().isEmpty()) throw new FileNotFoundException("Invalid file name");
        VirtualFile parent = VirtualFileSystemProvider.getInstance().getFile(abs.getParent());
        if (parent == null || !parent.isDirectory()) throw new FileNotFoundException(abs.getPath());
        try {
            parent.createFile(abs.getName());
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        VirtualFile target = VirtualFileSystemProvider.getInstance().getFile(abs.getPath());
        if (target == null || !target.isFile()) throw new FileNotFoundException("Could not create file " + abs.getPath());
        accessor = target.createAccessor(false, true, append);
        if (accessor == null) throw new FileNotFoundException(abs.getPath());
    }

    public FileDescriptor getFD() throws IOException { open(); return new FileDescriptor(accessor); }
    @Override public void write(int b) throws IOException { one[0] = (byte) b; write(one, 0, 1); }
    @Override public void write(byte[] b, int off, int len) throws IOException { open(); accessor.write(b, off, len); }
    @Override public void flush() throws IOException { open(); accessor.flush(); }

    @Override public void close() throws IOException {
        if (accessor != null) accessor.close();
        accessor = null;
    }

    private void open() throws IOException { if (accessor == null) throw new IOException("Stream is closed"); }
}
