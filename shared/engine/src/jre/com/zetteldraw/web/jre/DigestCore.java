package com.zetteldraw.web.jre;

interface DigestCore {
    boolean bigEndian();
    void init();
    void compress(byte[] b, int off);
    byte[] finish();
    DigestCore copy();
}
