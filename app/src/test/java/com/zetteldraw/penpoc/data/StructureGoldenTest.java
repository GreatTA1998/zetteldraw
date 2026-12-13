package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.NotebookEntity;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Runs the shared structure vectors against the app's own place, move, and delete. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class StructureGoldenTest {
    private static final int PAGE = 800;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private RoomBoardRepository repo;
    private JSONObject vectors;

    @Before
    public void setUp() throws Exception {
        device = new Device("golden", tmp.newFolder("golden"), 3_000_000L);
        repo = device.repo;
        vectors = new JSONObject(new String(Files.readAllBytes(vectorFile().toPath()), StandardCharsets.UTF_8));
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void pageVectorsMatchTheApp() throws Exception {
        JSONArray pages = vectors.getJSONArray("pages");
        for (int i = 0; i < pages.length(); i++) {
            JSONObject vector = pages.getJSONObject(i);
            String notebook = repo.createNotebook("src-" + vector.getString("name")).id();
            repo.ensureSheet(notebook, PAGE);
            Map<String, String> ids = inkPages(notebook, vector.getJSONArray("source"), vector.getJSONObject("strokes"));
            String op = vector.getString("op");
            if ("reorder".equals(op)) {
                String before = vector.isNull("before") ? null : ids.get(vector.getString("before"));
                String page = ids.get(vector.getString("page"));
                boolean placed = repo.placePageBefore(page, before);
                if (page.equals(before)) assertFalse(vector.getString("name"), placed);
                else assertTrue(vector.getString("name"), placed);
                assertEquals(vector.getString("name"), names(repo.pages(notebook), ids), namesOf(vector.getJSONArray("expect")));
            } else if ("delete".equals(op)) {
                assertTrue(repo.deletePage(ids.get(vector.getString("page"))));
                repo.commitPendingDelete();
                assertEquals(vector.getString("name"), names(repo.pages(notebook), ids), namesOf(vector.getJSONArray("expect")));
            } else {
                String dest = repo.createNotebook("dst-" + vector.getString("name")).id();
                repo.ensureSheet(dest, PAGE);
                ids.putAll(inkPages(dest, vector.getJSONArray("dest"), vector.getJSONObject("strokes")));
                String before = vector.isNull("before") ? null : ids.get(vector.getString("before"));
                assertTrue(repo.placePageBefore(ids.get(vector.getString("page")), before, dest));
                assertEquals(names(repo.pages(notebook), ids), namesOf(vector.getJSONArray("expectSource")));
                assertEquals(names(repo.pages(dest), ids), namesOf(vector.getJSONArray("expectDest")));
            }
        }
    }

    @Test
    public void logMutationsMatchTheSharedVectors() throws Exception {
        JSONArray pages = vectors.getJSONArray("pages");
        for (int i = 0; i < pages.length(); i++) {
            JSONObject vector = pages.getJSONObject(i);
            NotebookPaper source = paper(vector.getJSONArray("source"), vector.getJSONObject("strokes"));
            String op = vector.getString("op");
            if ("delete".equals(op)) {
                source.tearDelete(source.indexOfSliceId(vector.getString("page")));
                assertEquals(vector.getString("name"), sliceIds(source), namesOf(vector.getJSONArray("expect")));
            } else if ("reorder".equals(op)) {
                String before = vector.isNull("before") ? null : vector.getString("before");
                String page = vector.getString("page");
                if (!page.equals(before)) {
                    int slice = source.indexOfSliceId(page);
                    if (before == null) source.tearMoveAfter(slice, source, source.sliceCount() - 1);
                    else source.tearMoveBefore(slice, source, source.indexOfSliceId(before));
                }
                assertEquals(vector.getString("name"), sliceIds(source), namesOf(vector.getJSONArray("expect")));
            } else {
                NotebookPaper dest = paper(vector.getJSONArray("dest"), vector.getJSONObject("strokes"));
                String before = vector.isNull("before") ? null : vector.getString("before");
                int slice = source.indexOfSliceId(vector.getString("page"));
                if (before == null) source.tearMoveAfter(slice, dest, dest.sliceCount() - 1);
                else source.tearMoveBefore(slice, dest, dest.indexOfSliceId(before));
                assertEquals(sliceIds(source), namesOf(vector.getJSONArray("expectSource")));
                assertEquals(sliceIds(dest), namesOf(vector.getJSONArray("expectDest")));
            }
        }
    }

    private static NotebookPaper paper(JSONArray names, JSONObject strokes) throws Exception {
        NotebookPaper paper = NotebookPaper.empty(PAGE, PAGE);
        for (int i = 0; i < names.length(); i++) {
            String name = names.getString(i);
            paper.appendBlankPage(name);
            paper.appendStroke(TestStrokes.stroke(20f, 40f + i * PAGE));
        }
        return paper;
    }

    private static List<String> sliceIds(NotebookPaper paper) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < paper.sliceCount(); i++) out.add(paper.sliceId(i));
        return out;
    }

    @Test
    public void treeVectorsMatchTheApp() throws Exception {
        for (BoardRepository.NotebookInfo seed : new ArrayList<>(repo.notebooks())) {
            repo.deleteNotebook(seed.id());
        }
        JSONArray trees = vectors.getJSONArray("trees");
        for (int i = 0; i < trees.length(); i++) {
            JSONObject vector = trees.getJSONObject(i);
            Map<String, String> ids = new HashMap<>();
            JSONArray notebooks = vector.getJSONArray("notebooks");
            for (int n = 0; n < notebooks.length(); n++) {
                JSONObject row = notebooks.getJSONObject(n);
                BoardRepository.NotebookInfo created = repo.createNotebook(row.getString("name"));
                ids.put(row.getString("name"), created.id());
            }
            for (int n = 0; n < notebooks.length(); n++) {
                JSONObject row = notebooks.getJSONObject(n);
                String parentName = row.isNull("parent") ? null : row.getString("parent");
                NotebookEntity stored = device.db.dao().notebook(ids.get(row.getString("name")));
                stored.position = row.getString("position");
                stored.parentId = parentName == null ? null : ids.getOrDefault(parentName, parentName);
                device.db.dao().upsertNotebook(stored);
            }
            if (vector.has("shown")) {
                JSONObject shown = vector.getJSONObject("shown");
                for (Iterator<String> names = shown.keys(); names.hasNext(); ) {
                    String name = names.next();
                    String expect = shown.isNull(name) ? null : ids.get(shown.getString(name));
                    assertEquals(vector.getString("name") + " " + name, expect, parentOf(ids.get(name)));
                }
            }
            JSONObject place = vector.getJSONObject("place");
            String parent = place.isNull("parent") ? null : ids.get(place.getString("parent"));
            String before = place.isNull("before") ? null : ids.get(place.getString("before"));
            String snapshot = snapshot(ids);
            boolean ok = repo.placeNotebook(ids.get(place.getString("notebook")), parent, before);
            if (vector.optBoolean("refused")) {
                assertFalse(vector.getString("name"), ok);
                assertEquals(snapshot, snapshot(ids));
            } else {
                assertTrue(vector.getString("name"), ok);
                if (vector.optBoolean("noop")) assertEquals(snapshot, snapshot(ids));
            }
            assertParents(vector, "expectParent", ids, true);
            assertParents(vector, "expectStoredParent", ids, false);
            if (vector.has("expectPosition")) {
                JSONObject positions = vector.getJSONObject("expectPosition");
                for (Iterator<String> names = positions.keys(); names.hasNext(); ) {
                    String name = names.next();
                    assertEquals(positions.getString(name), device.db.dao().notebook(ids.get(name)).position);
                }
            }
            if (vector.has("expectOrder")) {
                JSONObject order = vector.getJSONObject("expectOrder");
                for (Iterator<String> names = order.keys(); names.hasNext(); ) {
                    String parentName = names.next();
                    String parentId = "top".equals(parentName) ? null : ids.get(parentName);
                    assertEquals(childIds(parentId, ids), namesOf(order.getJSONArray(parentName)));
                }
            }
            for (String id : ids.values()) repo.deleteNotebook(id);
        }
    }

    private void assertParents(JSONObject vector, String key, Map<String, String> ids, boolean shown) throws Exception {
        if (!vector.has(key)) return;
        JSONObject parents = vector.getJSONObject(key);
        for (Iterator<String> names = parents.keys(); names.hasNext(); ) {
            String name = names.next();
            String expect = parents.isNull(name) ? null : ids.get(parents.getString(name));
            if (expect == null && !parents.isNull(name)) expect = parents.getString(name);
            String actual = shown ? parentOf(ids.get(name)) : device.db.dao().notebook(ids.get(name)).parentId;
            assertEquals(vector.getString("name") + " " + name, expect, actual);
        }
    }

    private Map<String, String> inkPages(String notebook, JSONArray names, JSONObject strokes) throws Exception {
        Map<String, String> ids = new HashMap<>();
        for (int i = 0; i < names.length(); i++) {
            String name = names.getString(i);
            Board page = repo.createPage(notebook);
            TestInk.draw(page, 20f + i);
            repo.saveInk(page);
            ids.put(name, page.id);
            assertTrue(strokes.has(name));
        }
        return ids;
    }

    private List<String> names(List<Board> pages, Map<String, String> ids) {
        Map<String, String> byId = new HashMap<>();
        for (Map.Entry<String, String> each : ids.entrySet()) byId.put(each.getValue(), each.getKey());
        List<String> out = new ArrayList<>();
        for (Board page : pages) out.add(byId.get(page.id));
        return out;
    }

    private List<String> namesOf(JSONArray array) throws Exception {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) out.add(array.getString(i));
        return out;
    }

    private String parentOf(String id) {
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (each.id().equals(id)) return each.parentId();
        }
        throw new AssertionError("not listed: " + id);
    }

    private List<String> childIds(String parentId, Map<String, String> ids) {
        Map<String, String> byId = new HashMap<>();
        for (Map.Entry<String, String> each : ids.entrySet()) byId.put(each.getValue(), each.getKey());
        List<String> out = new ArrayList<>();
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (java.util.Objects.equals(each.parentId(), parentId) && byId.containsKey(each.id())) {
                out.add(byId.get(each.id()));
            }
        }
        return out;
    }

    private String snapshot(Map<String, String> ids) {
        StringBuilder out = new StringBuilder();
        for (String id : ids.values()) {
            NotebookEntity row = device.db.dao().notebook(id);
            out.append(id).append(':').append(row.parentId).append(':').append(row.position).append('|');
        }
        return out.toString();
    }

    private static File vectorFile() {
        File dir = new File(System.getProperty("user.dir"));
        while (dir != null) {
            File file = new File(dir, "app/src/test/resources/testdata/structure-vectors.json");
            if (file.isFile()) return file;
            file = new File(dir, "src/test/resources/testdata/structure-vectors.json");
            if (file.isFile()) return file;
            dir = dir.getParentFile();
        }
        throw new AssertionError("structure-vectors.json not found");
    }
}
