package com.zetteldraw.penpoc;

/** Create-page soft tip: Ready ≥20MB enter / &lt;12MB clear; one tip/epoch/notebook; one/process. */
public final class SoftLimitGate {
    public static final long ENTER_BYTES = 20_000_000L;
    public static final long CLEAR_BYTES = 12_000_000L;

    private boolean sessionUsed;
    private String tipped;

    /** @return true when the soft snackbar should show (non-blocking). */
    public boolean noteCreate(String notebookKey, long readyBytes) {
        String key = notebookKey == null ? "" : notebookKey;
        if (readyBytes < CLEAR_BYTES && key.equals(tipped)) {
            tipped = null;
        }
        if (readyBytes < ENTER_BYTES || sessionUsed || key.equals(tipped)) {
            return false;
        }
        tipped = key;
        sessionUsed = true;
        return true;
    }
}
