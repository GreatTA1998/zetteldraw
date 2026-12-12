package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Read-only Java replay of cloud_* heads. Skips unless CLOUD_REPLAY_DIR is set. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class CloudHeadReplayTest {
    @Test
    public void cloudHeadsReplayAndMatchTheIndex() throws Exception {
        String dir = System.getProperty("cloud.replay.dir", System.getenv("CLOUD_REPLAY_DIR"));
        if (dir == null || dir.isBlank()) return;
        JSONObject manifest = new JSONObject(new String(Files.readAllBytes(Path.of(dir, "manifest.json")), StandardCharsets.UTF_8));
        JSONArray heads = manifest.getJSONArray("heads");
        for (int i = 0; i < heads.length(); i++) {
            JSONObject head = heads.getJSONObject(i);
            String hash = head.getString("ink_hash");
            byte[] bytes = Files.readAllBytes(Path.of(dir, hash + ".zdl"));
            NotebookPaper paper = NotebookPaper.replay(bytes);
            assertEquals(hash, bytes.length, paper.bytes().length);
            assertTrue(hash, paper.healDamagedSlices().isEmpty());
            JSONArray expected = head.getJSONArray("page_ids");
            List<String> ids = new ArrayList<>();
            for (int s = 0; s < paper.sliceCount(); s++) ids.add(paper.sliceId(s));
            assertEquals(hash, expected.length(), ids.size());
            for (int s = 0; s < ids.size(); s++) assertEquals(hash + " " + s, expected.getString(s), ids.get(s));
        }
    }
}
