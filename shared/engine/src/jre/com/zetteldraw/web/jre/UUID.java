package com.zetteldraw.web.jre;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import com.zetteldraw.web.WebCrypto;

public final class UUID implements Comparable<UUID> {
    private final long msb;
    private final long lsb;

    public UUID(long msb, long lsb) { this.msb = msb; this.lsb = lsb; }
    public long getMostSignificantBits() { return msb; }
    public long getLeastSignificantBits() { return lsb; }
    public int version() { return (int) ((msb >> 12) & 0x0f); }

    public static UUID randomUUID() {
        byte[] b = WebCrypto.randomBytes(16).copyToJavaArray();
        b[6] = (byte) ((b[6] & 0x0f) | 0x40);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        return of(b);
    }

    public static UUID nameUUIDFromBytes(byte[] name) {
        byte[] b;
        try {
            b = MessageDigest.getInstance("MD5").digest(name);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not supported");
        }
        b[6] = (byte) ((b[6] & 0x0f) | 0x30);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        return of(b);
    }

    private static UUID of(byte[] b) {
        long m = 0, l = 0;
        for (int i = 0; i < 8; i++) m = (m << 8) | (b[i] & 0xff);
        for (int i = 8; i < 16; i++) l = (l << 8) | (b[i] & 0xff);
        return new UUID(m, l);
    }

    public static UUID fromString(String s) {
        String[] p = s.split("-");
        if (p.length != 5) throw new IllegalArgumentException("Invalid UUID string: " + s);
        long m = (((Long.parseLong(p[0], 16) << 16) | Long.parseLong(p[1], 16)) << 16) | Long.parseLong(p[2], 16);
        long l = (Long.parseLong(p[3], 16) << 48) | Long.parseLong(p[4], 16);
        return new UUID(m, l);
    }

    private static String hex(long v, int digits) {
        String s = Long.toHexString(v);
        while (s.length() < digits) s = "0" + s;
        return s.substring(s.length() - digits);
    }

    @Override public String toString() {
        return hex(msb >>> 32, 8) + "-" + hex(msb >>> 16, 4) + "-" + hex(msb, 4) + "-" + hex(lsb >>> 48, 4) + "-" + hex(lsb, 12);
    }
    @Override public int hashCode() { long h = msb ^ lsb; return (int) (h >> 32) ^ (int) h; }
    @Override public boolean equals(Object o) { return o instanceof UUID && ((UUID) o).msb == msb && ((UUID) o).lsb == lsb; }
    @Override public int compareTo(UUID o) { int c = Long.compare(msb, o.msb); return c != 0 ? c : Long.compare(lsb, o.lsb); }
}
