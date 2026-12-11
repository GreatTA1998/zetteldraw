package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.zetteldraw.penpoc.data.db.NotebookLogEntity;
import com.zetteldraw.penpoc.data.db.OutboxEntry;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;

/**
 * Prepare Syncing changes used to re-stage every large Ready log (one per push
 * round) even after blob PUT. With remembered remote hashes, many large logs
 * pack into one meta-only batch.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PreparePushBatchingTest {
    private static final int LARGE = SyncStore.INLINE_BLOB_MAX_BYTES + 64 * 1024;
    private static final int LOGS = 20;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Device device;
    private RoomBoardRepository repo;

    @Before
    public void setUp() throws Exception {
        device = new Device("prep", tmp.newFolder("prep"), 20_000_000L);
        repo = device.repo;
        assertTrue(device.ensureReady());
    }

    @After
    public void tearDown() {
        device.close();
    }

    @Test
    public void knownRemoteHashesPackManyLargeLogsInOnePushRound() throws Exception {
        List<String> sheetIds = seedLargeLogs(LOGS, /*remember=*/ false);
        clearOutboxKeepOnlyLogs(sheetIds);
        int roundsBefore = countLogPushRounds();
        assertEquals("one large blob per batch before remember", LOGS, roundsBefore);

        List<String> sheetIds2 = seedLargeLogs(LOGS, /*remember=*/ true);
        clearOutboxKeepOnlyLogs(sheetIds2);
        int roundsAfter = countLogPushRounds();
        assertEquals("meta-only: all large logs in one batch", 1, roundsAfter);
    }

    private List<String> seedLargeLogs(int n, boolean remember) throws Exception {
        ArrayList<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            BoardRepository.NotebookInfo nb = repo.createNotebook((remember ? "m" : "n") + i);
            assertTrue(device.ensureReady(nb.id()));
            String sheetId = NotebookPaper.sheetId(nb.id());
            ids.add(sheetId);
            File zdl = new File(device.inkDir(), sheetId + ".zdl");
            byte[] bytes = new byte[LARGE];
            Arrays.fill(bytes, (byte) ((remember ? 0x60 : 0x40) + (i % 40)));
            try (FileOutputStream out = new FileOutputStream(zdl)) {
                out.write(bytes);
            }
            String hash = InkFileStore.sha256(bytes);
            NotebookLogEntity row = device.db.dao().notebookLog(sheetId);
            row.inkHash = hash;
            row.inkBytes = (long) bytes.length;
            row.updatedAt = device.tick();
            device.db.dao().upsertNotebookLog(row);
            if (remember) {
                repo.rememberRemoteInkHash(hash);
            }
        }
        return ids;
    }

    /** Drop notebook/link outbox noise so rounds measure large-log packing only. */
    private void clearOutboxKeepOnlyLogs(List<String> sheetIds) {
        for (OutboxEntry e : device.db.dao().outboxBatch(10_000)) {
            device.db.dao().deleteOutbox(e.entity, e.id);
        }
        for (String sheetId : sheetIds) {
            OutboxEntry e = new OutboxEntry();
            e.entity = OutboxEntry.LOG;
            e.id = sheetId;
            e.op = OutboxEntry.UPSERT;
            e.queuedAt = device.tick();
            device.db.dao().upsertOutbox(e);
        }
    }

    private int countLogPushRounds() {
        int rounds = 0;
        while (repo.outboxSize() > 0 && rounds < 1000) {
            SyncStore.PushBatch batch = repo.pendingPush(50);
            if (batch.logs.isEmpty()) {
                break;
            }
            rounds++;
            for (NotebookLogEntity log : batch.logs) {
                device.db.dao().deleteOutbox(OutboxEntry.LOG, log.id);
            }
        }
        return rounds;
    }
}
