package com.zetteldraw.penpoc.data;

import com.zetteldraw.penpoc.data.generated.PositionsCore;

/**
 * Fractional position keys. The algorithm lives in shared/sync/src/order.ts;
 * PositionsCore.java is generated from that file.
 */
public final class Positions {
    private Positions() {}

    /** A key strictly between {@code a} and {@code b}; either may be null for an open end. */
    public static String between(String a, String b) {
        return PositionsCore.positionBetween(a, b);
    }

    /** Key that sorts after {@code last} (null when the list is empty). */
    public static String after(String last) {
        return between(last, null);
    }

    /** True when {@code key} is a base-62 fractional position. Stored junk is false and does not throw. */
    static boolean isOrderKey(String key) {
        return PositionsCore.isOrderKey(key);
    }
}
