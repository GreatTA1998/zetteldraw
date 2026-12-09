package com.zetteldraw.penpoc;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Application;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.NotebookEntity;
import com.zetteldraw.penpoc.data.db.PageLinkEntity;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens a real library the way Elton does: cold start (Scratchpad), then each
 * notebook from the chip menu. The library is a Compact &amp; back-up run
 * ({@code <sheetId>.zdl} + {@code manifest.json}); backups carry no links, so
 * {@code ZD_LINKS} ({@code sourcePageId>targetPageId,...}) adds them back.
 * Skipped unless {@code ZD_LIBRARY} names the folder; {@code ZD_OPEN} limits it
 * to one title. Fails when anything throws or any notebook's ink changes on disk.
 * Driven by {@code scripts/repro-library-open.sh}; never commit a real library.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class LibraryOpenHarnessTest {
    @Test
    public void everyNotebookOpensWithoutCrashOrAlteredInk() throws Exception {
        String dir = System.getenv("ZD_LIBRARY");
        assumeTrue("set ZD_LIBRARY to a backup folder", dir != null && !dir.isEmpty());
        File library = new File(dir);
        JSONObject manifest = new JSONObject(new String(
                Files.readAllBytes(new File(library, "manifest.json").toPath()), StandardCharsets.UTF_8));
        Context app = ApplicationProvider.getApplicationContext();
        File ink = new File(app.getFilesDir(), "ink");
        assertTrue(ink.mkdirs() || ink.isDirectory());
        ZettelDatabase db = ZettelDatabase.open(app);
        Map<String, String> before = new LinkedHashMap<>();
        for (Iterator<String> keys = manifest.keys(); keys.hasNext(); ) {
            String id = keys.next();
            File zdl = new File(library, id + ".zdl");
            if (!zdl.isFile()) {
                continue;
            }
            Files.copy(zdl.toPath(), new File(ink, id + ".zdl").toPath());
            before.put(id, sha(new File(ink, id + ".zdl")));
            if (id.equals(NotebookPaper.SCRATCHPAD_ID)) {
                continue;
            }
            NotebookEntity row = new NotebookEntity();
            row.id = id;
            row.title = manifest.getJSONObject(id).optString("label", id);
            row.position = String.format("a%03d", before.size());
            db.dao().upsertNotebook(row);
        }
        String links = System.getenv("ZD_LINKS");
        for (String pair : links == null || links.isEmpty() ? new String[0] : links.split(",")) {
            PageLinkEntity link = new PageLinkEntity();
            link.id = "harness-" + pair;
            link.sourceId = pair.split(">")[0];
            link.targetId = pair.split(">")[1];
            db.dao().upsertPageLink(link);
        }
        db.close();

        String only = System.getenv("ZD_OPEN");
        List<String> failures = new ArrayList<>();
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        ShadowLooper.idleMainLooper();
        View root = controller.get().getWindow().getDecorView();
        for (String id : before.keySet()) {
            String title = manifest.getJSONObject(id).optString("label", id);
            if (id.equals(NotebookPaper.SCRATCHPAD_ID) || only != null && !only.isEmpty() && !only.equals(title)) {
                continue;
            }
            String outcome;
            int replays = RoomBoardRepository.logReplays.get();
            try {
                NavClicks.openNotebook(root, title);
                ShadowLooper.idleMainLooper();
                outcome = "opened, " + pageSlots(root) + " page slots, "
                        + (RoomBoardRepository.logReplays.get() - replays) + " logs replayed";
            } catch (Throwable t) {
                outcome = "THREW " + t;
                t.printStackTrace();
                failures.add(title + ": " + t);
            }
            System.out.println("zd-harness " + title + " (" + id + "): " + outcome);
        }
        controller.pause().stop().destroy();
        for (Map.Entry<String, String> each : before.entrySet()) {
            File live = new File(ink, each.getKey() + ".zdl");
            if (!live.isFile() || !sha(live).equals(each.getValue())) {
                failures.add(manifest.getJSONObject(each.getKey()).optString("label") + ": ink changed on disk");
            }
        }
        for (String name : ink.list()) {
            if (name.contains(".corrupt.")) {
                failures.add("quarantined " + name);
            }
        }
        String heal = CrashStateReport.read(app.getFilesDir());
        System.out.println("zd-harness crash-state: " + (heal == null ? "(none)" : heal.replace('\n', ' ')));
        assertTrue(String.join("\n", failures), failures.isEmpty());
    }

    private static String sha(File file) throws Exception {
        return InkFileStore.sha256(Files.readAllBytes(file.toPath()));
    }

    /** Page-number labels ("k/n") on screen, one per laid-out page. */
    private static int pageSlots(View view) {
        if (view instanceof ViewGroup) {
            int n = 0;
            for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
                n += pageSlots(((ViewGroup) view).getChildAt(i));
            }
            return n;
        }
        return view instanceof TextView && ((TextView) view).getText().toString().matches("\\d+/\\d+") ? 1 : 0;
    }
}
