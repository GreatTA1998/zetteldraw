package com.zetteldraw.penpoc.data.db;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

/** Mirrors {@code notebooks} in server/migrations. */
@Entity(tableName = "notebooks")
public class NotebookEntity {
    @PrimaryKey
    @NonNull
    public String id = "";
    @NonNull
    public String title = "";
    @NonNull
    public String position = "";
    /** Null when this notebook is top-level. Metadata only: not an ink merge. */
    @ColumnInfo(name = "parent_id")
    public String parentId;
    @ColumnInfo(name = "created_at")
    public long createdAt;
    @ColumnInfo(name = "updated_at")
    public long updatedAt;
    /** Server revision this row was last synced at; 0 = never pushed. */
    public long rev;
    @ColumnInfo(name = "deleted_at")
    public Long deletedAt;
    /** View/filter flag: hidden from the default hierarchy, kept in Compact & sync. */
    public boolean archived;

    public NotebookEntity copy() {
        NotebookEntity c = new NotebookEntity();
        c.id = id;
        c.title = title;
        c.position = position;
        c.parentId = parentId;
        c.createdAt = createdAt;
        c.updatedAt = updatedAt;
        c.rev = rev;
        c.deletedAt = deletedAt;
        c.archived = archived;
        return c;
    }
}
