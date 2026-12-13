package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.data.db.NotebookEntity;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Loads the same byte fixtures as the TypeScript tests and checks the app writers. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class LogByteGoldenTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private JSONObject manifest;

    @Before
    public void setUp() throws Exception {
        device = new Device("bytes", tmp.newFolder("bytes"), 4_000_000L);
        manifest = new JSONObject(new String(Files.readAllBytes(testdata("log-bytes.json").toPath()), StandardCharsets.UTF_8));
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void paperMutationsMatchTheFixtureBytes() throws Exception {
        byte[] source = fixture("bytes-source.zdl");
        byte[] dest = fixture("bytes-dest.zdl");
        NotebookPaper deleted = NotebookPaper.replay(source);
        deleted.tearDelete(deleted.indexOfSliceId(manifest.getString("deletePage")));
        assertAligned(deleted.bytes(), "bytes-delete.zdl", source);
        NotebookPaper undone = NotebookPaper.replay(source);
        NotebookPaper.State before = undone.snapshot();
        undone.tearDelete(undone.indexOfSliceId(manifest.getString("deletePage")));
        undone.restore(before);
        assertArrayEquals(fixture("bytes-undo.zdl"), undone.bytes());
        assertEquals(sha(fixture("bytes-undo.zdl")), sha(undone.bytes()));
        byte[] torn = align(deleted.bytes(), fixture("bytes-delete.zdl"), source);
        NotebookPaper split = NotebookPaper.replay(torn);
        ByteArrayOutputStream compact = new ByteArrayOutputStream();
        split.writeCompacted(compact);
        assertAligned(compact.toByteArray(), "bytes-split.zdl", source, torn);
        NotebookPaper reordered = NotebookPaper.replay(source);
        int slice = reordered.indexOfSliceId(manifest.getString("reorderPage"));
        reordered.tearMoveAfter(slice, reordered, reordered.sliceCount() - 1);
        assertAligned(reordered.bytes(), "bytes-reorder.zdl", source);
        NotebookPaper moveSrc = NotebookPaper.replay(source);
        NotebookPaper moveDst = NotebookPaper.replay(dest);
        moveSrc.tearMoveBefore(moveSrc.indexOfSliceId(manifest.getString("movePage")), moveDst, moveDst.indexOfSliceId(manifest.getString("moveBefore")));
        assertAligned(moveSrc.bytes(), "bytes-move-source.zdl", source);
        assertAligned(moveDst.bytes(), "bytes-move-dest.zdl", source, dest);
    }

    @Test
    public void repositoryMutationsMatchTheFixtureBytes() throws Exception {
        byte[] source = fixture("bytes-source.zdl");
        byte[] dest = fixture("bytes-dest.zdl");
        String notebook = seed("src", source);
        String other = seed("dst", dest);
        assertTrue(device.repo.ensureSheet(notebook, 800, 800));
        assertTrue(device.repo.ensureSheet(other, 800, 800));
        String page = manifest.getString("deletePage");
        assertTrue(device.repo.deletePage(page));
        device.repo.commitPendingDelete();
        assertAligned(disk(notebook), "bytes-delete.zdl", source);
        String undoNb = seed("undo", source);
        assertTrue(device.repo.ensureSheet(undoNb, 800, 800));
        assertTrue(device.repo.deletePage(page));
        assertTrue(device.repo.undoPendingDelete());
        assertArrayEquals(fixture("bytes-undo.zdl"), disk(undoNb));

        String reorderNb = seed("reorder", source);
        assertTrue(device.repo.ensureSheet(reorderNb, 800, 800));
        assertEquals(3, device.repo.pages(reorderNb).size());
        assertTrue(device.repo.placePageBefore(manifest.getString("reorderPage"), null, reorderNb));
        assertAligned(disk(reorderNb), "bytes-reorder.zdl", source);

        String moveSrc = seed("move-src", source);
        String moveDst = seed("move-dst", dest);
        assertTrue(device.repo.ensureSheet(moveSrc, 800, 800));
        assertTrue(device.repo.ensureSheet(moveDst, 800, 800));
        assertEquals(3, device.repo.pages(moveSrc).size());
        assertEquals(1, device.repo.pages(moveDst).size());
        assertTrue(device.repo.placePageBefore(manifest.getString("movePage"), manifest.getString("moveBefore"), moveDst));
        assertAligned(disk(moveSrc), "bytes-move-source.zdl", source);
        assertAligned(disk(moveDst), "bytes-move-dest.zdl", source, dest);

        String placeNb = seed("place", source);
        assertTrue(device.repo.ensureSheet(placeNb, 800, 800));
        JSONObject place = manifest.getJSONObject("place");
        Map<String, String> ids = new HashMap<>();
        for (int i = 0; i < place.getJSONArray("notebooks").length(); i++) {
            JSONObject row = place.getJSONArray("notebooks").getJSONObject(i);
            BoardRepository.NotebookInfo created = device.repo.createNotebook(row.getString("name"));
            ids.put(row.getString("name"), created.id());
            NotebookEntity stored = device.db.dao().notebook(created.id());
            stored.position = row.getString("position");
            stored.parentId = row.isNull("parent") ? null : row.getString("parent");
            device.db.dao().upsertNotebook(stored);
        }
        String parent = place.isNull("parent") ? null : ids.get(place.getString("parent"));
        String beforeId = place.isNull("before") ? null : ids.get(place.getString("before"));
        assertTrue(device.repo.placeNotebook(ids.get(place.getString("notebook")), parent, beforeId));
        JSONObject positions = place.getJSONObject("expectPosition");
        for (Iterator<String> names = positions.keys(); names.hasNext(); ) {
            String name = names.next();
            assertEquals(positions.getString(name), device.db.dao().notebook(ids.get(name)).position);
        }
        JSONObject parents = place.getJSONObject("expectParent");
        for (Iterator<String> names = parents.keys(); names.hasNext(); ) {
            String name = names.next();
            String expect = parents.isNull(name) ? null : ids.get(parents.getString(name));
            assertEquals(expect, device.db.dao().notebook(ids.get(name)).parentId);
        }
        assertArrayEquals(source, disk(placeNb));
        assertEquals(manifest.getJSONObject("files").getJSONObject("bytes-source.zdl").getString("sha256"), sha(disk(placeNb)));
    }

    private String seed(String title, byte[] log) throws Exception {
        String id = device.repo.createNotebook(title).id();
        Files.write(new File(device.inkDir(), NotebookPaper.sheetId(id) + ".zdl").toPath(), log);
        assertTrue(device.repo.ensureSheet(id, 800, 800));
        return id;
    }

    private byte[] disk(String notebook) throws Exception {
        return Files.readAllBytes(new File(device.inkDir(), NotebookPaper.sheetId(notebook) + ".zdl").toPath());
    }

    private void assertAligned(byte[] actual, String name, byte[]... inputs) throws Exception {
        byte[] expected = fixture(name);
        byte[] aligned = align(actual, expected, inputs);
        assertEquals(name, manifest.getJSONObject("files").getJSONObject(name).getString("sha256"), sha(aligned));
        assertArrayEquals(name, expected, aligned);
    }

    private static byte[] align(byte[] actual, byte[] expected, byte[]... inputs) throws Exception {
        Set<String> known = new HashSet<>();
        for (byte[] input : inputs) {
            NotebookPaper paper = NotebookPaper.replay(input);
            for (int i = 0; i < paper.sliceCount(); i++) known.add(paper.sliceId(i));
            for (String id : paper.strokeIdSet()) known.add(id);
        }
        Map<String, String> expectIds = new HashMap<>();
        NotebookPaper golden = NotebookPaper.replay(expected);
        for (InkStroke stroke : strokes(golden)) {
            if (!known.contains(stroke.id)) expectIds.put(geom(stroke), stroke.id);
        }
        Map<String, String> rename = new HashMap<>();
        NotebookPaper live = NotebookPaper.replay(actual);
        for (InkStroke stroke : strokes(live)) {
            if (known.contains(stroke.id)) continue;
            String id = expectIds.get(geom(stroke));
            if (id == null) throw new AssertionError("split piece is not in the golden log");
            rename.put(stroke.id, id);
        }
        List<String> minted = tearIds(actual, inputs[0].length);
        List<String> goldenIds = tearIds(expected, inputs[0].length);
        assertEquals(goldenIds.size(), minted.size());
        for (int i = 0; i < minted.size(); i++) rename.put(minted.get(i), goldenIds.get(i));
        String text = new String(actual, StandardCharsets.ISO_8859_1);
        for (Map.Entry<String, String> each : rename.entrySet()) {
            assertEquals(each.getKey().length(), each.getValue().length());
            text = text.replace(each.getKey(), each.getValue());
        }
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final class InkStroke {
        final String id;
        final String geom;
        InkStroke(String id, String geom) {
            this.id = id;
            this.geom = geom;
        }
    }

    private static List<InkStroke> strokes(NotebookPaper paper) {
        List<InkStroke> out = new ArrayList<>();
        for (com.zetteldraw.penpoc.InkRenderer.InkStroke stroke : paper.strokes()) {
            out.add(new InkStroke(stroke.id, geom(stroke)));
        }
        return out;
    }

    private static String geom(InkStroke stroke) {
        return stroke.geom;
    }

    private static String geom(com.zetteldraw.penpoc.InkRenderer.InkStroke stroke) {
        StringBuilder out = new StringBuilder();
        float[] widths = stroke.widthCopy();
        for (int i = 0; i < stroke.points.size(); i++) {
            if (i > 0) out.append(';');
            var p = stroke.points.get(i);
            out.append(p.x).append(',').append(p.y).append(',').append(p.timestamp).append(',').append(widths[i]);
        }
        return out.toString();
    }

    private static List<String> tearIds(byte[] bytes, int prefix) throws Exception {
        List<String> ids = new ArrayList<>();
        if (bytes.length <= prefix || (bytes[prefix] & 0xff) != 4) return ids;
        java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(bytes);
        in.position(prefix + 10);
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            int len = in.getShort() & 0xffff;
            byte[] raw = new byte[len];
            in.get(raw);
            ids.add(new String(raw, StandardCharsets.UTF_8));
        }
        return ids;
    }

    private byte[] fixture(String name) throws Exception {
        byte[] bytes = Files.readAllBytes(testdata(name).toPath());
        JSONObject file = manifest.getJSONObject("files").getJSONObject(name);
        assertEquals(name, file.getInt("bytes"), bytes.length);
        assertEquals(name, file.getString("sha256"), sha(bytes));
        return bytes;
    }

    private static String sha(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder out = new StringBuilder();
        for (byte b : digest) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static File testdata(String name) {
        File dir = new File(System.getProperty("user.dir"));
        while (dir != null) {
            File file = new File(dir, "app/src/test/resources/testdata/" + name);
            if (file.isFile()) return file;
            file = new File(dir, "src/test/resources/testdata/" + name);
            if (file.isFile()) return file;
            dir = dir.getParentFile();
        }
        throw new AssertionError(name + " not found");
    }
}
