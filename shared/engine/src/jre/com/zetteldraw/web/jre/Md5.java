package com.zetteldraw.web.jre;

final class Md5 implements DigestCore {

    private static final int[] S = {7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21};
    private static final int[] T = new int[64];
    static { for (int i = 0; i < 64; i++) T[i] = (int) (long) (Math.abs(Math.sin(i + 1)) * 4294967296.0); }
    private final int[] h = new int[4];
    private final int[] x = new int[16];

    Md5() { init(); }
    public DigestCore copy() { Md5 c = new Md5(); System.arraycopy(h, 0, c.h, 0, 4); return c; }
    public boolean bigEndian() { return false; }
    public void init() { h[0] = 0x67452301; h[1] = 0xefcdab89; h[2] = 0x98badcfe; h[3] = 0x10325476; }

    public void compress(byte[] b, int off) {
        for (int i = 0; i < 16; i++, off += 4) x[i] = (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8) | ((b[off + 2] & 0xff) << 16) | (b[off + 3] << 24);
        int a = h[0], bb = h[1], c = h[2], d = h[3];
        for (int i = 0; i < 64; i++) {
        int f, g;
        if (i < 16) { f = (bb & c) | (~bb & d); g = i; }
        else if (i < 32) { f = (d & bb) | (~d & c); g = (5 * i + 1) & 15; }
        else if (i < 48) { f = bb ^ c ^ d; g = (3 * i + 5) & 15; }
        else { f = c ^ (bb | ~d); g = (7 * i) & 15; }
        int t = d; d = c; c = bb;
        bb = bb + Integer.rotateLeft(a + f + T[i] + x[g], S[(i >> 4) * 4 + (i & 3)]);
        a = t;
        }
        h[0] += a; h[1] += bb; h[2] += c; h[3] += d;
    }

    public byte[] finish() {
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) out[i] = (byte) (h[i >> 2] >>> (8 * (i & 3)));
        return out;
    }
    }
