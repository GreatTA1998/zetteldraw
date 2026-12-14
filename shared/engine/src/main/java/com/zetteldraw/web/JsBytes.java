package com.zetteldraw.web;

import org.teavm.interop.Address;
import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;
import org.teavm.runtime.heap.Heap;

/**
 * JS bytes into a Java array. {@code copyToJavaArray} crosses into wasm once
 * per byte, which is about two seconds on a notebook log. One typed-array
 * set into linear memory, then a word copy, moves the same bytes in one pass.
 * {@code zdmem} is the engine module's memory, stashed by the worker before load.
 */
final class JsBytes {
    private static final int CHUNK = 1 << 16;
    private static final Address SCRATCH = Heap.alloc(CHUNK);

    private JsBytes() {
    }

    static byte[] copy(Int8Array src) {
        byte[] out = new byte[length(src)];
        into(out, 0, src);
        return out;
    }

    /** Copies {@code src} into {@code dest} at {@code offset}. Returns how many bytes. */
    static int into(byte[] dest, int offset, Int8Array src) {
        int n = length(src);
        int addr = SCRATCH.toInt();
        for (int off = 0; off < n; ) {
            int len = Math.min(CHUNK, n - off);
            splat(addr, src, off, len);
            Address p = SCRATCH;
            int o = offset + off;
            int words = len >>> 2;
            for (int i = 0; i < words; i++) {
                int v = p.getInt();
                dest[o] = (byte) v;
                dest[o + 1] = (byte) (v >>> 8);
                dest[o + 2] = (byte) (v >>> 16);
                dest[o + 3] = (byte) (v >>> 24);
                p = p.add(4);
                o += 4;
            }
            for (int i = words << 2; i < len; i++) {
                dest[offset + off + i] = p.getByte();
                p = p.add(1);
            }
            off += len;
        }
        return n;
    }

    @JSBody(params = "a", script = "return a.length;")
    private static native int length(Int8Array a);

    /** Wasm linear memory is little-endian; {@link #into} reads the words back that way. */
    @JSBody(params = {"addr", "src", "off", "len"}, script =
            "new Uint8Array(zdmem.buffer).set(src.subarray(off, off + len), addr);")
    private static native void splat(int addr, Int8Array src, int off, int len);
}
