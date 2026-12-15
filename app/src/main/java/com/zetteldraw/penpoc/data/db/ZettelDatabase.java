package com.zetteldraw.penpoc.data.db;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.zetteldraw.penpoc.LaunchLog;

/**
 * Room version may lead the shared sync {@code schema_version} for device-only
 * columns ({@code sync_state}, {@code outbox}). Synced tables still match
 * {@code server/migrations/}; {@code SchemaContractTest} enforces that.
 * Bumping {@link #SCHEMA_VERSION} still means a matching server migration.
 */
@Database(
        entities = {NotebookEntity.class, NotebookLogEntity.class, PageLinkEntity.class,
                OutboxEntry.class, SyncState.class},
        version = ZettelDatabase.ROOM_VERSION,
        exportSchema = true)
public abstract class ZettelDatabase extends RoomDatabase {
    /** Shared sync contract — must equal {@code server/migrations} count. */
    public static final int SCHEMA_VERSION = 5;
    /** Local Room DB; may exceed {@link #SCHEMA_VERSION} for device-only cols. */
    public static final int ROOM_VERSION = 7;

    /**
     * Drops the per-page {@code boards} entity from the app. The table and its
     * rows are left on disk untouched: no app code has read them since every
     * notebook moved to its ink log, and leaving them costs nothing.
     */
    public static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
        }
    };

    public static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE sync_state ADD COLUMN restoring INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN archived INTEGER NOT NULL DEFAULT 0");
        }
    };

    /** Page links by the two page ids. No ink, and no foreign key: a page id is a slice id on a notebook's log, not a row in any table. */
    public static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `page_links` ("
                    + "`id` TEXT NOT NULL, `source_id` TEXT NOT NULL, `target_id` TEXT NOT NULL, "
                    + "`created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `rev` INTEGER NOT NULL, "
                    + "`deleted_at` INTEGER, PRIMARY KEY(`id`))");
        }
    };

    /** Nullable parent. Null is top-level. The column is metadata, not an ink merge. */
    public static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN parent_id TEXT");
        }
    };

    /**
     * Adds the notebook ink log beside the per-page rows. Does not touch
     * {@code boards} or their ink files, so a v19 install still has its pages.
     */
    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `notebook_logs` ("
                    + "`id` TEXT NOT NULL, `notebook_id` TEXT, `ink_hash` TEXT, `ink_bytes` INTEGER NOT NULL, "
                    + "`slice_height` INTEGER NOT NULL, `conflict_of` TEXT, `created_at` INTEGER NOT NULL, "
                    + "`updated_at` INTEGER NOT NULL, `rev` INTEGER NOT NULL, `deleted_at` INTEGER, "
                    + "PRIMARY KEY(`id`))");
        }
    };
    /** Every migration, oldest first. The app and the install-over tests open with this one list. */
    public static final Migration[] MIGRATIONS = {
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7};

    private static final String NAME = "zetteldraw.db";

    public abstract ZettelDao dao();

    /**
     * Main-thread access is allowed on purpose: a pen-up write is one small
     * row plus one ink file and must finish before the next stroke.
     */
    public static ZettelDatabase open(Context context) {
        return Room.databaseBuilder(context.getApplicationContext(), ZettelDatabase.class, NAME)
                .allowMainThreadQueries()
                .addMigrations(MIGRATIONS)
                .addCallback(new Callback() {
                    @Override
                    public void onCreate(@NonNull SupportSQLiteDatabase db) {
                        LaunchLog.mark("database created new and empty at " + db.getPath());
                    }

                    @Override
                    public void onOpen(@NonNull SupportSQLiteDatabase db) {
                        LaunchLog.mark("database opened, version " + db.getVersion());
                    }

                    @Override
                    public void onDestructiveMigration(@NonNull SupportSQLiteDatabase db) {
                        LaunchLog.mark("database WIPED by a destructive migration");
                    }
                })
                .build();
    }
}
