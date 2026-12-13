package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

public class PositionsTest {
    @Test
    public void matchesReferenceVectors() {
        assertEquals("a0", Positions.between(null, null));
        assertEquals("a1", Positions.between("a0", null));
        assertEquals("Zz", Positions.between(null, "a0"));
        assertEquals("a0V", Positions.between("a0", "a1"));
        assertEquals("a1V", Positions.between("a1", "a2"));
        assertEquals("a0l", Positions.between("a0V", "a1"));
        assertEquals("ZzV", Positions.between("Zz", "a0"));
        assertEquals("a0", Positions.between("Zz", "a1"));
        assertEquals("Xzzz", Positions.between(null, "Y00"));
        assertEquals("c000", Positions.between("bzz", null));
        assertEquals("a0G", Positions.between("a0", "a0V"));
        assertEquals("a08", Positions.between("a0", "a0G"));
        assertEquals("b127", Positions.between("b125", "b129"));
        assertEquals("a1", Positions.between("a0", "a1V"));
        assertEquals("a0", Positions.between("Zz", "a01"));
        assertEquals("a0", Positions.between(null, "a0V"));
        assertEquals("b99", Positions.between(null, "b999"));
    }

    @Test
    public void appendingNewestAlwaysSortsLast() {
        String last = null;
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            String next = Positions.after(last);
            if (last != null) {
                assertTrue(last + " < " + next, last.compareTo(next) < 0);
            }
            keys.add(next);
            last = next;
        }
        List<String> sorted = new ArrayList<>(keys);
        Collections.sort(sorted);
        assertEquals(keys, sorted);
        assertTrue("keys stay short", last.length() <= 4);
    }

    @Test
    public void randomInsertsKeepInsertionOrder() {
        Random random = new Random(7);
        List<String> ordered = new ArrayList<>();
        ordered.add(Positions.between(null, null));
        for (int i = 0; i < 2000; i++) {
            int at = random.nextInt(ordered.size() + 1);
            String before = at == 0 ? null : ordered.get(at - 1);
            String after = at == ordered.size() ? null : ordered.get(at);
            String key = Positions.between(before, after);
            if (before != null) {
                assertTrue(before.compareTo(key) < 0);
            }
            if (after != null) {
                assertTrue(key.compareTo(after) < 0);
            }
            ordered.add(at, key);
        }
        List<String> sorted = new ArrayList<>(ordered);
        Collections.sort(sorted);
        assertEquals(ordered, sorted);
    }

    @Test
    public void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> Positions.between("a1", "a0"));
        assertThrows(IllegalArgumentException.class, () -> Positions.between("a0", "a0"));
        assertThrows(IllegalArgumentException.class, () -> Positions.between("a00", null));
        assertThrows(IllegalArgumentException.class, () -> Positions.between("", null));
        assertThrows(IllegalArgumentException.class, () -> Positions.between("zzzz-stress-b", null));
    }

    @Test
    public void stressKeysAreNotOrderKeys() {
        assertFalse(Positions.isOrderKey("zzzz-stress-a"));
        assertFalse(Positions.isOrderKey("zzzz-stress-b"));
        assertTrue(Positions.isOrderKey("a0"));
        assertFalse(Positions.isOrderKey(null));
    }

    @Test
    public void matchesSharedOrderVectors() throws Exception {
        JSONObject vectors = new JSONObject(new String(Files.readAllBytes(vectorFile().toPath()), StandardCharsets.UTF_8));
        JSONArray keys = vectors.getJSONArray("keys");
        boolean sawStressA = false;
        boolean sawStressB = false;
        for (int i = 0; i < keys.length(); i++) {
            JSONObject row = keys.getJSONObject(i);
            String key = row.isNull("key") ? null : row.getString("key");
            assertEquals(String.valueOf(key), row.getBoolean("order"), Positions.isOrderKey(key));
            if ("zzzz-stress-a".equals(key)) sawStressA = !row.getBoolean("order");
            if ("zzzz-stress-b".equals(key)) sawStressB = !row.getBoolean("order");
        }
        assertTrue(sawStressA && sawStressB);

        JSONArray between = vectors.getJSONArray("between");
        for (int i = 0; i < between.length(); i++) {
            JSONObject row = between.getJSONObject(i);
            String a = nullable(row, "a");
            String b = nullable(row, "b");
            if (row.has("error")) {
                assertThrows(row.getString("name"), IllegalArgumentException.class, () -> Positions.between(a, b));
            } else {
                String key = row.getString("key");
                assertEquals(row.getString("name"), key, Positions.between(a, b));
                if (a != null) assertTrue(a.compareTo(key) < 0);
                if (b != null) assertTrue(key.compareTo(b) < 0);
            }
        }

        String last = null;
        JSONArray append = vectors.getJSONArray("append");
        for (int i = 0; i < append.length(); i++) {
            JSONObject row = append.getJSONObject(i);
            String key = Positions.after(nullable(row, "a"));
            assertEquals(row.getString("key"), key);
            if (last != null) assertTrue(last.compareTo(key) < 0);
            last = key;
        }

        String first = "a0";
        JSONArray prepend = vectors.getJSONArray("prepend");
        for (int i = 0; i < prepend.length(); i++) {
            JSONObject row = prepend.getJSONObject(i);
            String key = Positions.between(null, row.getString("b"));
            assertEquals(row.getString("key"), key);
            assertTrue(key.compareTo(first) < 0);
            first = key;
        }

        JSONArray lasts = vectors.getJSONArray("last");
        for (int i = 0; i < lasts.length(); i++) {
            JSONObject row = lasts.getJSONObject(i);
            assertEquals(row.getString("name"), nullable(row, "key"), lastValid(row.getJSONArray("positions")));
        }
        JSONArray neighbors = vectors.getJSONArray("neighbor");
        for (int i = 0; i < neighbors.length(); i++) {
            JSONObject row = neighbors.getJSONObject(i);
            assertEquals(
                    row.getString("name"),
                    nullable(row, "key"),
                    neighbor(row.getJSONArray("positions"), row.getInt("from"), row.getInt("dir")));
        }
    }

    /** Same scan RoomBoardRepository uses when appending a notebook. Invalid stored keys are skipped. */
    private static String lastValid(JSONArray positions) throws Exception {
        String last = null;
        for (int i = 0; i < positions.length(); i++) {
            String position = positions.isNull(i) ? null : positions.getString(i);
            if (!Positions.isOrderKey(position)) continue;
            if (last == null || position.compareTo(last) > 0) last = position;
        }
        return last;
    }

    private static String neighbor(JSONArray positions, int from, int dir) throws Exception {
        for (int i = from; i >= 0 && i < positions.length(); i += dir) {
            String position = positions.isNull(i) ? null : positions.getString(i);
            if (Positions.isOrderKey(position)) return position;
        }
        return null;
    }

    private static String nullable(JSONObject row, String name) throws Exception {
        return row.isNull(name) ? null : row.getString(name);
    }

    private static File vectorFile() {
        File dir = new File(System.getProperty("user.dir"));
        while (dir != null) {
            File file = new File(dir, "shared/zdl/testdata/order-vectors.json");
            if (file.isFile()) return file;
            dir = dir.getParentFile();
        }
        throw new AssertionError("order-vectors.json not found");
    }
}
