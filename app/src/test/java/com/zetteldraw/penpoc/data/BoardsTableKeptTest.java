package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import androidx.room.Room;
import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The app no longer has a per-page {@code boards} entity. Upgrading a v6
 * install must open cleanly and leave every old row exactly where it was:
 * nothing is dropped, so nothing an old install held can be lost.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class BoardsTableKeptTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void upgradeFromV6KeepsEveryOldPageRow() throws Exception {
        File root = new File(System.getProperty("zd.repoRoot", ".."));
        File json = new File(root, "app/schemas/com.zetteldraw.penpoc.data.db.ZettelDatabase/6.json");
        JSONObject v6 = new JSONObject(new String(Files.readAllBytes(json.toPath()), StandardCharsets.UTF_8))
                .getJSONObject("database");
        File file = new File(tmp.getRoot(), "zetteldraw.db");
        SQLiteDatabase raw = SQLiteDatabase.openOrCreateDatabase(file, null);
        JSONArray entities = v6.getJSONArray("entities");
        for (int i = 0; i < entities.length(); i++) {
            JSONObject entity = entities.getJSONObject(i);
            String table = entity.getString("tableName");
            raw.execSQL(entity.getString("createSql").replace("${TABLE_NAME}", table));
            JSONArray indices = entity.optJSONArray("indices");
            for (int j = 0; indices != null && j < indices.length(); j++) {
                JSONObject index = indices.getJSONObject(j);
                raw.execSQL(index.getString("createSql").replace("${TABLE_NAME}", table)
                        .replace("${INDEX_NAME}", index.getString("name")));
            }
        }
        JSONArray setup = v6.getJSONArray("setupQueries");
        for (int i = 0; i < setup.length(); i++) {
            raw.execSQL(setup.getString(i));
        }
        raw.execSQL("INSERT INTO boards (id, notebook_id, position, ink_hash, ink_bytes, created_at, updated_at, rev)"
                + " VALUES ('old-page', NULL, 'a', 'old-hash', 7, 1, 2, 3)");
        raw.setVersion(6);
        raw.close();

        ZettelDatabase db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(),
                        ZettelDatabase.class, file.getPath())
                .allowMainThreadQueries()
                .addMigrations(ZettelDatabase.MIGRATIONS)
                .build();
        try {
            assertEquals(ZettelDatabase.ROOM_VERSION, db.getOpenHelper().getWritableDatabase().getVersion());
            assertTrue(db.dao().liveNotebooks() != null);
            try (Cursor c = db.getOpenHelper().getReadableDatabase()
                    .query("SELECT id, ink_hash, ink_bytes FROM boards")) {
                assertTrue("the old row is still there", c.moveToFirst());
                assertEquals("old-page", c.getString(0));
                assertEquals("old-hash", c.getString(1));
                assertEquals(7L, c.getLong(2));
                assertEquals(1, c.getCount());
            }
        } finally {
            db.close();
        }
    }
}
