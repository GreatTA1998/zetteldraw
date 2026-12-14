package com.zetteldraw.web.jre;

import java.security.NoSuchAlgorithmException;

/** SHA-256 and MD5, the two digests Boox code asks for. */
public class MessageDigest implements Cloneable {
    private final String algorithm;
    private final DigestCore core;
    private final byte[] block = new byte[64];
    private int fill;
    private long length;

    private MessageDigest(String algorithm, DigestCore core) { this.algorithm = algorithm; this.core = core; }

    public static MessageDigest getInstance(String algorithm) throws NoSuchAlgorithmException {
        if ("SHA-256".equalsIgnoreCase(algorithm)) return new MessageDigest("SHA-256", new Sha256());
        if ("MD5".equalsIgnoreCase(algorithm)) return new MessageDigest("MD5", new Md5());
        throw new NoSuchAlgorithmException(algorithm);
    }

    public String getAlgorithm() { return algorithm; }
    public void update(byte b) { block[fill++] = b; length++; if (fill == 64) { core.compress(block, 0); fill = 0; } }
    public void update(byte[] b) { update(b, 0, b.length); }

    public void update(byte[] b, int off, int len) {
        length += len;
        if (fill > 0) {
            int n = Math.min(len, 64 - fill);
            System.arraycopy(b, off, block, fill, n);
            fill += n; off += n; len -= n;
            if (fill < 64) return;
            core.compress(block, 0);
            fill = 0;
        }
        for (; len >= 64; off += 64, len -= 64) core.compress(b, off);
        System.arraycopy(b, off, block, 0, len);
        fill = len;
    }

    public byte[] digest(byte[] b) { update(b); return digest(); }

    public byte[] digest() {
        long bits = length * 8;
        byte[] pad = new byte[(fill < 56 ? 56 : 120) - fill + 8];
        pad[0] = (byte) 0x80;
        for (int i = 0; i < 8; i++) pad[pad.length - 1 - i] = (byte) (core.bigEndian() ? bits >>> (8 * i) : bits >>> (8 * (7 - i)));
        update(pad);
        byte[] out = core.finish();
        reset();
        return out;
    }

    @Override
    public Object clone() {
        MessageDigest copy = new MessageDigest(algorithm, core.copy());
        System.arraycopy(block, 0, copy.block, 0, fill);
        copy.fill = fill;
        copy.length = length;
        return copy;
    }

    public void reset() { fill = 0; length = 0; core.init(); }

}
