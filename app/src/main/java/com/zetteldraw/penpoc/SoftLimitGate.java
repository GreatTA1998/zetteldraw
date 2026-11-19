package com.zetteldraw.penpoc;

import java.util.HashSet;

/**
 * Create-page soft memory tip: Ready ≥ {@link #ENTER_BYTES} enters soft risk;
 * Ready &lt; {@link #CLEAR_BYTES} clears the epoch (hysteresis). One tip per
 * epoch per notebook; at most one snackbar per process start.
 */
public final class SoftLimitGate {
    public static final long ENTER_BYTES = 20_000_000L;
    public static final long CLEAR_BYTES = 12_000_000L;

    private boolean sessionUsed;
    private final HashSet<String> tippedEpoch = new HashSet<>();

    /**
     * Call on Create page with that notebook's Ready byte size. Returns true
     * when the soft snackbar should show (non-blocking).
     */
    public boolean noteCreate(String notebookKey, long readyBytes) {
        String key = notebookKey == null ? "" : notebookKey;
        if (readyBytes < CLEAR_BYTES) {
            tippedEpoch.remove(key);
        }
        if (readyBytes < ENTER_BYTES || sessionUsed || tippedEpoch.contains(key)) {
            return false;
        }
        tippedEpoch.add(key);
        sessionUsed = true;
        return true;
    }
}
