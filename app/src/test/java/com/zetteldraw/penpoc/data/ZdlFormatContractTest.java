package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Device writer/reader must stay locked to {@code shared/zdl/versions.json}
 * and accept every committed golden fixture the TS codec accepts.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ZdlFormatContractTest {
    private static File repoRoot() {
        return new File(System.getProperty("zd.repoRoot", ".."));
    }

    @Test
    public void writerVersionMatchesSharedContract() throws Exception {
        File versionsFile = new File(repoRoot(), "shared/zdl/versions.json");
        JSONObject versions = new JSONObject(
                new String(Files.readAllBytes(versionsFile.toPath()), StandardCharsets.UTF_8));
        assertEquals(
                "NotebookPaper.WRITER_VERSION must equal shared/zdl/versions.json writerVersion",
                versions.getInt("writerVersion"),
                NotebookPaper.WRITER_VERSION);

        JSONArray supported = versions.getJSONArray("supportedVersions");
        Set<Integer> fromJson = new HashSet<>();
        for (int i = 0; i < supported.length(); i++) {
            fromJson.add(supported.getInt(i));
        }
        Set<Integer> fromJava = new HashSet<>();
        for (int v : NotebookPaper.SUPPORTED_VERSIONS) {
            fromJava.add(v);
        }
        assertEquals(
                "NotebookPaper.SUPPORTED_VERSIONS must equal shared/zdl/versions.json supportedVersions",
                fromJson,
                fromJava);
        assertTrue(
                "readers must cover the writer version",
                fromJson.contains(NotebookPaper.WRITER_VERSION));
        assertEquals(versions.getInt("legacyPageWidth"), NotebookPaper.PAGE_WIDTH);
    }

    @Test
    public void deviceReaderAcceptsEverySupportedGoldenFixture() throws Exception {
        File dir = new File(repoRoot(), "shared/zdl/testdata");
        assertTrue("missing " + dir, dir.isDirectory());
        File[] fixtures = dir.listFiles((d, name) -> name.endsWith(".zdl"));
        assertTrue("no fixtures", fixtures != null && fixtures.length > 0);
        Arrays.sort(fixtures);
        for (File fixture : fixtures) {
            byte[] bytes = Files.readAllBytes(fixture.toPath());
            int version = bytes.length >= 4 ? (bytes[3] & 0xff) : -1;
            boolean supported = false;
            for (int v : NotebookPaper.SUPPORTED_VERSIONS) {
                if (v == version) {
                    supported = true;
                    break;
                }
            }
            if (!supported) {
                try {
                    NotebookPaper.replay(bytes);
                    fail(fixture.getName() + " should reject unsupported version " + version);
                } catch (IOException e) {
                    assertTrue(
                            fixture.getName() + ": " + e.getMessage(),
                            e.getMessage().contains("unsupported notebook log"));
                }
                continue;
            }
            NotebookPaper paper = NotebookPaper.replay(bytes);
            assertTrue(fixture.getName() + " pageWidth", paper.pageWidth > 0);
            assertTrue(fixture.getName() + " sliceHeight", paper.sliceHeight > 0);
        }
    }

    @Test
    public void writerEmitsContractWriterVersion() {
        NotebookPaper paper = NotebookPaper.empty(1860, 2200);
        byte[] bytes = paper.bytes();
        assertEquals(NotebookPaper.WRITER_VERSION, bytes[3] & 0xff);
    }
}
