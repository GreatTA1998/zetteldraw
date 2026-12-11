package com.zetteldraw.penpoc.data.db;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

/**
 * Device-only singleton: pull cursor, last successful sync, and the restoring
 * freeze gate. Not part of the shared sync schema_version contract.
 */
@Entity(tableName = "sync_state")
public class SyncState {
    public static final int SINGLETON = 1;

    @PrimaryKey
    public int id = SINGLETON;
    public long cursor;
    @ColumnInfo(name = "last_ok_at")
    public Long lastOkAt;
    /**
     * True from sign-in-with-existing-account until the first full cloud restore
     * completes. Survives crash so the UI resumes frozen (no pen / edits / push).
     */
    @ColumnInfo(name = "restoring")
    public boolean restoring;
}
