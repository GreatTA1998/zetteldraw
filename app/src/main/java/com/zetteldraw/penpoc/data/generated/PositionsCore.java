package com.zetteldraw.penpoc.data.generated;

/**
 * Generated from shared/sync/src/order.ts by scripts/generate-positions.mjs.
 * Do not edit. Change order.ts and regenerate.
 *
 * Order keys sort by plain byte order, so SQLite BINARY and Postgres COLLATE "C"
 * agree with String.compareTo. A bad key throws IllegalArgumentException.
 * isOrderKey is false for stored junk such as zzzz-stress-b and does not throw.
 */
public final class PositionsCore {
    static final String DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final String ZERO = String.valueOf(DIGITS.charAt(0));
    private static final String LAST = String.valueOf(DIGITS.charAt(DIGITS.length() - 1));
    private static final String SMALLEST_INTEGER = "A" + ZERO.repeat(26);

    private PositionsCore() {}

    private static String[] chars(String text) {
        String[] out = new String[text.length()];
        for (int i = 0; i < text.length(); i++) out[i] = String.valueOf(text.charAt(i));
        return out;
    }

    /** JS slice: a start past the end is the empty string, not an exception. */
    private static String sliceFrom(String text, int start) {
        if (start < 0) start = 0;
        return start >= text.length() ? "" : text.substring(start);
    }

    private static String sliceRange(String text, int start, int end) {
        if (start < 0) start = 0;
        if (end < 0) end = 0;
        if (end > text.length()) end = text.length();
        if (start > end) start = end;
        return text.substring(start, end);
    }

    private static int integerLength(String head) {

        int code = (int) head.charAt(0);
        if (code >= 97 && code <= 122) return code - 97 + 2;
        if (code >= 65 && code <= 90) return 90 - code + 2;
        throw new IllegalArgumentException("invalid order key head: " + head);

    }

    private static String integerPart(String key) {

        int len = integerLength(String.valueOf(key.charAt(0)));
        if (len > key.length()) throw new IllegalArgumentException("invalid order key: " + key);
        return sliceRange(key, 0, len);

    }

    private static void validateOrderKey(String key) {

        if ((key == null || key.isEmpty()) || key.equals(SMALLEST_INTEGER)) throw new IllegalArgumentException("invalid order key: " + key);
        String i = integerPart(key);
        String f = sliceFrom(key, i.length());
        if (f.endsWith(ZERO)) throw new IllegalArgumentException("invalid order key: " + key);
        for (int k = 1; k < key.length(); k++) {
        if (DIGITS.indexOf(String.valueOf(key.charAt(k))) < 0) throw new IllegalArgumentException("invalid order key: " + key);
        }

    }

    private static String midpoint(String a, String b) {

        if (b != null && a.compareTo(b) >= 0) throw new IllegalArgumentException(a + " >= " + b);
        if (a.endsWith(ZERO) || (b != null && !b.isEmpty() && b.endsWith(ZERO))) throw new IllegalArgumentException("trailing zero");
        if (b != null && !b.isEmpty()) {
        int n = 0;
        while (n < b.length() && (n < a.length() ? String.valueOf(a.charAt(n)) : ZERO).equals(String.valueOf(b.charAt(n)))) n++;
        if (n > 0) return sliceRange(b, 0, n) + midpoint(sliceFrom(a, n), sliceFrom(b, n));
        }
        int digitA = (a != null && !a.isEmpty() ? DIGITS.indexOf(String.valueOf(a.charAt(0))) : 0);
        int digitB = (b != null ? DIGITS.indexOf(String.valueOf(b.charAt(0))) : DIGITS.length());
        if (digitB - digitA > 1) return String.valueOf(DIGITS.charAt((int) Math.round(0.5 * (digitA + digitB))));
        if (b != null && !b.isEmpty() && b.length() > 1) return String.valueOf(b.charAt(0));
        return String.valueOf(DIGITS.charAt(digitA)) + midpoint(sliceFrom(a, 1), null);

    }

    private static String incrementInteger(String x) {

        String head = String.valueOf(x.charAt(0));
        String[] digs = chars(sliceFrom(x, 1));
        boolean carry = true;
        for (int i = digs.length - 1; carry && i >= 0; i--) {
        int d = DIGITS.indexOf(digs[i]) + 1;
        if (d == DIGITS.length()) digs[i] = ZERO;
        else {
        digs[i] = String.valueOf(DIGITS.charAt(d));
        carry = false;
        }
        }
        if (!carry) return head + String.join("", digs);
        if (head.equals("Z")) return "a" + ZERO;
        if (head.equals("z")) return null;
        String h = String.valueOf((char) ((int) head.charAt(0) + 1));
        String rest = String.join("", digs);
        return (h + (h.compareTo("a") > 0 ? rest + ZERO : sliceRange(rest, 0, rest.length() - 1)));

    }

    private static String decrementInteger(String x) {

        String head = String.valueOf(x.charAt(0));
        String[] digs = chars(sliceFrom(x, 1));
        boolean borrow = true;
        for (int i = digs.length - 1; borrow && i >= 0; i--) {
        int d = DIGITS.indexOf(digs[i]) - 1;
        if (d == -1) digs[i] = LAST;
        else {
        digs[i] = String.valueOf(DIGITS.charAt(d));
        borrow = false;
        }
        }
        if (!borrow) return head + String.join("", digs);
        if (head.equals("a")) return "Z" + LAST;
        if (head.equals("A")) return null;
        String h = String.valueOf((char) ((int) head.charAt(0) - 1));
        String rest = String.join("", digs);
        return (h + (h.compareTo("Z") < 0 ? rest + LAST : sliceRange(rest, 0, rest.length() - 1)));

    }

    public static void assertWritablePosition(String position, String stored) {

        if (isOrderKey(position) || (stored != null && position.equals(stored))) return;
        throw new IllegalArgumentException("invalid order key: " + position);

    }

    public static boolean isOrderKey(String key) {

        if (key == null) return false;
        try {
        validateOrderKey(key);
        return true;
        } catch (RuntimeException ignored) {
        return false;
        }

    }

    public static String lastOrderKey(String[] positions) {

        String last = null;
        for (String position : positions) {
        if (!isOrderKey(position)) continue;
        if (last == null || position.compareTo(last) > 0) last = position;
        }
        return last;

    }

    public static String orderNeighbor(String[] positions, int from, int dir) {

        for (int i = from; i >= 0 && i < positions.length; i += dir) {
        String position = positions[i];
        if (isOrderKey(position)) return position;
        }
        return null;

    }

    public static String positionBetween(String a, String b) {

        try {
        return positionBetweenOrThrow(a, b);
        } catch (RuntimeException err) {
        throw new IllegalArgumentException(err.getMessage() != null ? err.getMessage() : "invalid order key");
        }

    }

    private static String positionBetweenOrThrow(String a, String b) {

        if (a != null) validateOrderKey(a);
        if (b != null) validateOrderKey(b);
        if (a != null && b != null && a.compareTo(b) >= 0) throw new IllegalArgumentException(a + " >= " + b);
        if (a == null) {
        if (b == null) return "a" + ZERO;
        String ib = integerPart(b);
        String fb = sliceFrom(b, ib.length());
        if (ib.equals(SMALLEST_INTEGER)) return ib + midpoint("", fb);
        if (ib.compareTo(b) < 0) return ib;
        String res = decrementInteger(ib);
        if (res == null) throw new IllegalArgumentException("cannot decrement any more");
        return res;
        }
        if (b == null) {
        String ia = integerPart(a);
        String fa = sliceFrom(a, ia.length());
        String i = incrementInteger(ia);
        return (i == null ? ia + midpoint(fa, null) : i);
        }
        String ia = integerPart(a);
        String fa = sliceFrom(a, ia.length());
        String ib = integerPart(b);
        String fb = sliceFrom(b, ib.length());
        if (ia.equals(ib)) return ia + midpoint(fa, fb);
        String i = incrementInteger(ia);
        if (i == null) throw new IllegalArgumentException("cannot increment any more");
        if (i.compareTo(b) < 0) return i;
        return ia + midpoint(fa, null);

    }
}
