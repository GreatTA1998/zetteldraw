package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.db.SyncState;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;

/**
 * Install-over of a restore that finished before lastOkAt was stamped.
 * Settings already shows the restore. Prepare must unlock without a re-restore.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PrepareGateInstallOverTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File dbFile;
    private ZettelDatabase db;

    @Before
    public void setUp() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = tmp.newFolder("apk-writer");
        dbFile = new File(root, "zetteldraw.db");
        db = open(context);
        SyncState state = new SyncState();
        state.restoring = false;
        state.cursor = 1637L;
        state.lastOkAt = null;
        db.dao().upsertSyncState(state);
        SyncConfig.markRestoreComplete(context, 50, 306, 1_733_891_280_000L);
        SyncConfig.noteLease(context, true, "", "APK", 1_733_891_280_000L);
        db.close();
    }

    @After
    public void tearDown() {
        if (db != null && db.isOpen()) {
            db.close();
        }
    }

    @Test
    public void finishedRestoreWithMissingSyncStampUnlocksWithoutWipe() {
        Context context = ApplicationProvider.getApplicationContext();
        db = open(context);
        RoomBoardRepository repo = repo(db, dbFile.getParentFile());
        assertEquals(0L, repo.lastSyncedAt());
        assertEquals(1637L, repo.pullCursor());
        assertFalse(repo.isRestoring());
        assertEquals(50, SyncConfig.lastRestoreNotebooks(context));
        assertEquals(306, SyncConfig.lastRestorePages(context));
        assertTrue(SyncConfig.liveWriter(context));
        assertTrue(SyncConfig.writerBlockMessage(context).isEmpty());
        // Old gate: lastSyncedAt == 0 blocked Prepare even though restore prefs exist.
        assertFalse(repo.lastSyncedAt() > 0L);
        assertTrue(PrepareGate.restoreComplete(repo.isRestoring(), repo.lastSyncedAt(),
                repo.pullCursor(), SyncConfig.lastRestoreAt(context)));

        long cursor = repo.pullCursor();
        PrepareGate.heal(repo, SyncConfig.lastRestoreAt(context), 1_800_000_000_000L);
        assertEquals(1_800_000_000_000L, repo.lastSyncedAt());
        assertEquals(cursor, repo.pullCursor());
        assertFalse(repo.isRestoring());
        assertTrue(PrepareGate.restoreComplete(repo.isRestoring(), repo.lastSyncedAt(),
                repo.pullCursor(), SyncConfig.lastRestoreAt(context)));
        assertTrue(dbFile.exists());
        assertTrue(dbFile.length() > 0);
    }

    @Test
    public void restoringStaysBlockedEvenIfCursorMoved() {
        assertFalse(PrepareGate.restoreComplete(true, 0L, 1637L, 1L));
        assertTrue(PrepareGate.restoreComplete(false, 0L, 1637L, 0L));
        assertFalse(PrepareGate.restoreComplete(false, 0L, 0L, 0L));
    }

    private ZettelDatabase open(Context context) {
        return Room.databaseBuilder(context, ZettelDatabase.class, dbFile.getPath())
                .allowMainThreadQueries()
                .addMigrations(ZettelDatabase.MIGRATION_1_2, ZettelDatabase.MIGRATION_2_3,
                        ZettelDatabase.MIGRATION_3_4, ZettelDatabase.MIGRATION_4_5,
                        ZettelDatabase.MIGRATION_5_6)
                .build();
    }

    private static RoomBoardRepository repo(ZettelDatabase database, File root) {
        return new RoomBoardRepository(database, new InkFileStore(new File(root, "ink")), InkMirror.NONE,
                Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
    }
}
