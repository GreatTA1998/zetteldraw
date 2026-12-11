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
 * Boox tip v263 ships Room schema 6 with restore-complete state
 * ({@code sync_state.restoring=0}, last sync set, Settings last-restore prefs).
 * Install-over of a same-schema tip must not wipe or re-enter restore.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class RestoreCompleteInstallOverTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File dbFile;
    private ZettelDatabase db;

    @Before
    public void setUp() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = tmp.newFolder("device");
        dbFile = new File(root, "zetteldraw.db");
        db = Room.databaseBuilder(context, ZettelDatabase.class, dbFile.getPath())
                .allowMainThreadQueries()
                .addMigrations(ZettelDatabase.MIGRATION_1_2, ZettelDatabase.MIGRATION_2_3,
                        ZettelDatabase.MIGRATION_3_4, ZettelDatabase.MIGRATION_4_5,
                        ZettelDatabase.MIGRATION_5_6)
                .fallbackToDestructiveMigrationOnDowngrade()
                .build();
        // Simulate v263 after "Restore complete: 50 notebooks, 306 pages".
        RoomBoardRepository repo = repo(db, root);
        repo.setRestoring(true);
        assertTrue(repo.isRestoring());
        repo.setRestoring(false);
        SyncState state = db.dao().syncState();
        assertFalse(state.restoring);
        state.lastOkAt = 1_700_000_000_000L;
        state.cursor = 1637L;
        db.dao().upsertSyncState(state);
        SyncConfig.markRestoreComplete(context, 50, 306, state.lastOkAt);
        db.close();
    }

    @After
    public void tearDown() {
        if (db != null && db.isOpen()) {
            db.close();
        }
    }

    @Test
    public void v263RestoreCompleteSurvivesSameSchemaReopen() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File root = dbFile.getParentFile();
        db = Room.databaseBuilder(context, ZettelDatabase.class, dbFile.getPath())
                .allowMainThreadQueries()
                .addMigrations(ZettelDatabase.MIGRATION_1_2, ZettelDatabase.MIGRATION_2_3,
                        ZettelDatabase.MIGRATION_3_4, ZettelDatabase.MIGRATION_4_5,
                        ZettelDatabase.MIGRATION_5_6)
                .build();
        assertEquals("Room stays on schema 6", ZettelDatabase.ROOM_VERSION, db.getOpenHelper().getReadableDatabase().getVersion());
        RoomBoardRepository repo = repo(db, root);
        assertFalse("must not re-freeze after restore complete", repo.isRestoring());
        assertEquals(1_700_000_000_000L, repo.lastSyncedAt());
        assertEquals(1637L, repo.pullCursor());
        assertEquals(1_700_000_000_000L, SyncConfig.lastRestoreAt(context));
        assertEquals(50, SyncConfig.lastRestoreNotebooks(context));
        assertEquals(306, SyncConfig.lastRestorePages(context));
        // Google + lastSyncedAt>0 must not flip restoring on again.
        assertFalse(repo.isRestoring());
        assertTrue(dbFile.exists());
        assertTrue("DB file must survive reopen (no wipe)", dbFile.length() > 0);
    }

    private static RoomBoardRepository repo(ZettelDatabase database, File root) {
        return new RoomBoardRepository(database, new InkFileStore(new File(root, "ink")), InkMirror.NONE,
                Runnable::run, Runnable::run, Runnable::run, System::currentTimeMillis);
    }
}
