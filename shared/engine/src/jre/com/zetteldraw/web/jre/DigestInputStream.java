package com.zetteldraw.web.jre;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

public class DigestInputStream extends FilterInputStream {
    protected MessageDigest digest;

    public DigestInputStream(InputStream in, MessageDigest digest) { super(in); this.digest = digest; }
    public MessageDigest getMessageDigest() { return digest; }

    @Override public int read() throws IOException {
        int b = in.read();
        if (b >= 0) digest.update((byte) b);
        return b;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        int n = in.read(b, off, len);
        if (n > 0) digest.update(b, off, n);
        return n;
    }
}
