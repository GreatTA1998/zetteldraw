package com.zetteldraw.web.jre;

import java.io.IOException;

import org.teavm.runtime.fs.VirtualFileAccessor;

/** sync() is the storage adapter's flush: the bytes are durable when it returns. */
public final class FileDescriptor {
    private final VirtualFileAccessor accessor;

    FileDescriptor(VirtualFileAccessor accessor) { this.accessor = accessor; }

    public boolean valid() { return accessor != null; }

    public void sync() throws SyncFailedException {
        try {
            accessor.flush();
        } catch (IOException e) {
            throw new SyncFailedException(e.getMessage());
        }
    }
}
