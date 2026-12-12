package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only Java replay gate. Each supplied log must replay whole, heal nothing,
 * and, when a sibling {@code .pages} file lists ids, match those ids.
 * Production cloud heads are checked the same way when {@code ZETTEL_CLOUD_HEADS}
 * names a directory. The gate does not write.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class JavaReplayGateTest {
    @Test
    public void supportedFixturesReplayWhole() throws Exception {
        File dir = fixtureDir();
        assertTrue(dir.isDirectory());
        for (String name : List.of(
                "bytes-delete.zdl", "bytes-dest.zdl", "bytes-move-dest.zdl", "bytes-move-source.zdl",
                "bytes-reorder.zdl", "bytes-source.zdl", "bytes-split.zdl", "bytes-undo.zdl",
                "v1-two-slices.zdl", "v2-all-ops.zdl")) {
            check(new File(dir, name), null);
        }
    }

    @Test
    public void cloudHeadsWhenSupplied() throws Exception {
        String named = System.getenv("ZETTEL_CLOUD_HEADS");
        if (named == null || named.isEmpty()) return;
        File dir = new File(named);
        File[] files = dir.listFiles((d, n) -> n.endsWith(".zdl"));
        if (files == null) fail("cloud head directory is unreadable: " + named);
        for (File file : files) {
            File pages = new File(dir, file.getName().replace(".zdl", ".pages"));
            List<String> want = pages.isFile() ? Files.readAllLines(pages.toPath()) : null;
            check(file, want);
        }
    }

    private static void check(File file, List<String> want) throws Exception {
        byte[] bytes = Files.readAllBytes(file.toPath());
        NotebookPaper paper = NotebookPaper.replay(bytes);
        if (!paper.logIs(bytes.length, InkFileStore.sha256(bytes))) {
            fail(file.getName() + " did not replay whole");
        }
        if (!paper.healDamagedSlices().isEmpty()) {
            fail(file.getName() + " needed healing");
        }
        if (want != null) {
            ArrayList<String> ids = new ArrayList<>();
            for (int i = 0; i < paper.sliceCount(); i++) ids.add(paper.sliceId(i));
            if (!ids.equals(want)) fail(file.getName() + " page ids differ from log_pages");
        }
    }

    private static File fixtureDir() {
        File here = new File("shared/zdl/testdata");
        if (here.isDirectory()) return here;
        return new File("../shared/zdl/testdata");
    }
}
