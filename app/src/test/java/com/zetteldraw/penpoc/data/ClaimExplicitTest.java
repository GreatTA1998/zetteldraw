package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** Hand back stays frozen until the confirmed Claim tap. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class ClaimExplicitTest {
    private static final int PAGE = 400;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private TinyHttp server;
    private final AtomicInteger claims = new AtomicInteger();
    private final AtomicInteger pulls = new AtomicInteger();

    @Before
    public void setUp() throws Exception {
        device = new Device("claim", tmp.newFolder("claim"), 8_000_000L);
        assertTrue(device.ensureReady());
        if (device.repo.scratchpadPages().isEmpty()) {
            device.repo.createPage(null);
        }
        Board blank = device.repo.scratchpadPages().get(0);
        for (int i = 0; i < 12; i++) {
            TestInk.appendCovering(blank.paper(), TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        device.repo.saveInk(blank);
        device.repo.markSynced(device.clock.get());
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
        device.close();
    }

    @Test
    public void automaticTriggersDoNotClaimWhileHandBackIsOpen() throws Exception {
        byte[] shorter = logBytes(4);
        server = handoffServer(shorter, false);
        long before = device.repo.localInkLogBytes(NotebookPaper.sheetId(null));
        String[] automatic = {
                "periodic-15min SyncWorker",
                "background syncNow SyncWorker",
                "resume stray run",
                "restore run",
                "Prepare transfer",
                "Compact back-up",
        };
        for (String trigger : automatic) {
            SyncEngine.Result r = "Compact back-up".equals(trigger)
                    ? engine().pushAndConfirm(line -> {})
                    : trigger.startsWith("Prepare")
                    ? engine().prepareTransfer(line -> {}, () -> false)
                    : engine().run();
            assertTrue(trigger, r.blockedAsNonWriter);
            assertEquals(trigger, SyncConfig.CLAIM_READY, r.writerBlockMessage);
            assertEquals(trigger, 0, claims.get());
            assertEquals(trigger, 0, pulls.get());
            assertEquals(trigger, before, device.repo.localInkLogBytes(NotebookPaper.sheetId(null)));
        }
    }

    @Test
    public void confirmedClaimAdoptsCloudAndShelvesPendingLocalInk() throws Exception {
        byte[] shorter = logBytes(4);
        server = handoffServer(shorter, true);
        String sheetId = NotebookPaper.sheetId(null);
        device.repo.saveInk(device.repo.scratchpadPages().get(0));
        long before = device.repo.localInkLogBytes(sheetId);

        SyncEngine.Result refused = engine().run();
        assertTrue(refused.blockedAsNonWriter);
        assertEquals(0, claims.get());
        assertEquals(before, device.repo.localInkLogBytes(sheetId));

        SyncEngine.Result claimed = engine().claimFromUser();
        assertFalse(claimed.blockedAsNonWriter);
        assertEquals("claimed", claimed.claimStatus);
        assertTrue(claims.get() >= 1);
        assertEquals(shorter.length, device.repo.localInkLogBytes(sheetId));
        assertFalse(device.db.dao().conflictLogCopies().isEmpty());
    }

    private TinyHttp handoffServer(byte[] shorter, boolean commitClaim) throws IOException {
        return new TinyHttp((path, body) -> {
            if (path.startsWith("/healthz")) {
                return "{\"ok\":true,\"schema_version\":" + ZettelDatabase.SCHEMA_VERSION + "}";
            }
            if (path.startsWith("/web/writer")) {
                return "{\"device_id\":\"cloud\",\"device_label\":\"Cloud\",\"claimed_at\":9,"
                        + "\"handoff_open\":true,\"state\":\"handoff_open\"}";
            }
            if (path.startsWith("/sync/claim-writer")) {
                claims.incrementAndGet();
                if (!commitClaim) {
                    return "{\"ok\":true,\"status\":\"claimed\"}";
                }
                long rev = new org.json.JSONObject(body).optLong("synced_rev", 0L);
                return rev < 7L
                        ? "{\"ok\":true,\"status\":\"pull_required\",\"handoff_rev\":7}"
                        : "{\"ok\":true,\"status\":\"claimed\"}";
            }
            if (path.startsWith("/sync/pull")) {
                pulls.incrementAndGet();
                String sheet = NotebookPaper.sheetId(null);
                return "{\"cursor\":7,\"has_more\":false,\"notebooks\":[],\"boards\":[],\"logs\":[{"
                        + "\"id\":\"" + sheet + "\",\"notebook_id\":null,\"ink_hash\":\""
                        + InkFileStore.sha256(shorter) + "\",\"ink_bytes\":" + shorter.length
                        + ",\"slice_height\":" + PAGE
                        + ",\"created_at\":1,\"updated_at\":9,\"rev\":7}],\"links\":[],\"blobs\":{}}";
            }
            if (path.startsWith("/sync/blob/")) {
                return shorter;
            }
            if (path.startsWith("/sync/push")) {
                return "{\"results\":[]}";
            }
            return "{\"ok\":true}";
        });
    }

    private SyncEngine engine() {
        SyncConfig config = new SyncConfig(
                "http://127.0.0.1:" + server.port(), "", "ya29.test-access",
                "t@example.com", "sub", true, "device-claim1");
        return new SyncEngine(device.repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION),
                config, device.clock::get);
    }

    private static byte[] logBytes(int slices) throws Exception {
        NotebookPaper paper = NotebookPaper.empty(PAGE);
        for (int i = 0; i < slices; i++) {
            TestInk.appendCovering(paper, TestInk.stroke(10f, i * PAGE + 20f, 8));
        }
        return paper.bytes();
    }
}
