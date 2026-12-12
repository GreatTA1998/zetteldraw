package com.zetteldraw.penpoc.sync;

import com.zetteldraw.penpoc.data.SyncStore;

/** Prepare is allowed when restore is complete, including a lease holder whose library is already seeded. */
public final class PrepareGate {
    private PrepareGate() {
    }

    public static boolean restoreComplete(boolean restoring, long lastSyncedAt,
                                          long pullCursor, long lastRestoreAt) {
        return !restoring && (lastSyncedAt > 0L || pullCursor > 0L || lastRestoreAt > 0L);
    }

    public static void heal(SyncStore store, long lastRestoreAt, long now) {
        if (!store.isRestoring() && store.lastSyncedAt() <= 0L
                && (store.pullCursor() > 0L || lastRestoreAt > 0L)) {
            store.markSynced(now);
        }
    }
}
