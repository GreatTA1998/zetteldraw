package com.zetteldraw.penpoc.data;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The old per-page model fails these: a crossing stroke was clipped to the
 * first page, a lasso could not move both sides in one shift, and a pull
 * could shelve one page of a line.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class NotebookPaperTest {
    private static TouchPoint point(float x, float y) {
        return new TouchPoint(x, y, 0.5f, 1f, 0, 0, 1_000L);
    }

    private static InkRenderer.InkStroke line(String id, float x, float y0, float y1) {
        ArrayList<TouchPoint> points = new ArrayList<>();
        points.add(point(x, y0));
        points.add(point(x, (y0 + y1) / 2f));
        points.add(point(x, y1));
        return InkRenderer.strokeFrom(id == null ? UUID.randomUUID().toString() : id, points);
    }

    @Test
    public void packedPointsKeepPenTimeAndTilt() throws Exception {
        long now = 1_765_700_000_000L;
        ArrayList<TouchPoint> points = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            points.add(new TouchPoint(30f + i, 40f, 0.4f, 3f, -60 + 20 * i, 45 - 9 * i, now + 7L * i));
        }
        NotebookPaper paper = NotebookPaper.empty(800);
        TestInk.appendCovering(paper, InkRenderer.strokeFrom("pen", points), "p0");

        InkRenderer.InkStroke back = NotebookPaper.replay(paper.bytes()).stroke("pen");

        for (int i = 0; i < points.size(); i++) {
            assertEquals(points.get(i).timestamp, back.points.get(i).timestamp);
            assertEquals(points.get(i).tiltX, back.points.get(i).tiltX);
            assertEquals(points.get(i).tiltY, back.points.get(i).tiltY);
        }
    }

    @Test
    public void newSheetsStoreCreatingDevicePageWidth() throws Exception {
        NotebookPaper air = NotebookPaper.empty(1860, 2200);
        assertEquals(1860, air.pageWidth);
        assertEquals(2200, air.sliceHeight);
        NotebookPaper again = NotebookPaper.replay(air.bytes());
        assertEquals(1860, again.pageWidth);
        assertEquals(2200, again.sliceHeight);
        assertEquals(NotebookPaper.PAGE_WIDTH, NotebookPaper.empty(1521).pageWidth);
        // v1 on-disk shape (no pageWidth field) still opens at Go 7 width.
        java.nio.ByteBuffer v1 = java.nio.ByteBuffer.allocate(12);
        v1.put((byte) 'Z').put((byte) 'D').put((byte) 'L').put((byte) 1);
        v1.putInt(1521);
        v1.putInt(0);
        NotebookPaper fromV1 = NotebookPaper.replay(v1.array());
        assertEquals(NotebookPaper.PAGE_WIDTH, fromV1.pageWidth);
        assertEquals(1521, fromV1.sliceHeight);
    }

    @Test
    public void replaySeesExtendGrownSlicesWithStrokes() throws Exception {
        // Explicit blank pages — appendStroke no longer soft-grows slices.
        NotebookPaper paper = NotebookPaper.empty(100);
        TestInk.appendCovering(paper, line(null, 4f, 10f, 20f));
        TestInk.appendCovering(paper, line(null, 4f, 210f, 250f));
        assertEquals(3, paper.sliceCount());
        NotebookPaper ready = NotebookPaper.replay(paper.bytes());
        assertEquals(2, ready.strokes().size());
        assertEquals(3, ready.sliceCount());
    }

    @Test
    public void lastInkedSliceIsRememberedWithoutWalkingPages() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(100);
        assertEquals(-1, paper.lastInkedSlice());
        TestInk.appendCovering(paper, line(null, 4f, 10f, 20f));
        assertEquals(0, paper.lastInkedSlice());
        TestInk.appendCovering(paper, line(null, 4f, 210f, 250f));
        assertEquals(2, paper.lastInkedSlice());
        assertEquals(3, paper.sliceCount());
        NotebookPaper again = NotebookPaper.replay(paper.bytes());
        assertEquals(2, again.lastInkedSlice());
        again.deleteIds(java.util.List.of(again.strokes().get(1).id));
        assertEquals(0, again.lastInkedSlice());
    }

    @Test
    public void aStrokeCrossingTwoSlicesIsOneId() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(1420);
        InkRenderer.InkStroke stroke = line(null, 40f, 1400f, 1500f);
        TestInk.appendCovering(paper, stroke);

        assertEquals(1, paper.strokes().size());
        assertEquals(stroke.id, paper.strokes().get(0).id);
        assertEquals(1400f, paper.strokes().get(0).points.get(0).y, 0.01f);
        assertEquals(1500f, paper.strokes().get(0).points.get(2).y, 0.01f);
        assertTrue(paper.sliceIndexAt(1400f) != paper.sliceIndexAt(1500f));

        NotebookPaper again = NotebookPaper.replay(paper.bytes());
        assertEquals(1, again.strokes().size());
        assertEquals(stroke.id, again.strokes().get(0).id);
        assertEquals(1500f, again.strokes().get(0).points.get(2).y, 0.01f);
    }

    @Test
    public void strokeColorTrailerReplaysAsBlack() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(200);
        ArrayList<TouchPoint> points = new ArrayList<>();
        points.add(new TouchPoint(10f, 20f, 0.5f, 1f, 0, 0, 1_000L));
        points.add(new TouchPoint(30f, 40f, 0.6f, 1f, 0, 0, 1_008L));
        InkRenderer.InkStroke colored = InkRenderer.strokeOwning(
                "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", points, 0xFF9ED9C8);
        TestInk.appendCovering(paper, colored);
        NotebookPaper again = NotebookPaper.replay(paper.bytes());
        assertEquals(android.graphics.Color.BLACK, again.strokes().get(0).color);
        assertEquals(colored.id, again.strokes().get(0).id);
    }

    /**
     * Slice placement for a selection sprite is paperOrigin − scroll. If a
     * board's stored origin drifts from the live log, seam-spanning ink looks
     * offset or doubled. Origins must track {@link NotebookPaper#origin(int)}.
     */
    @Test
    public void sliceOriginsMatchCumulativeHeightsForSeamAlignment() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("a", 10f, 100f, 200f));
        TestInk.appendCovering(paper, line("b", 10f, 1500f, 1600f));
        assertEquals(2, paper.sliceCount());
        assertEquals(0f, paper.origin(0), 0f);
        assertEquals(1420f, paper.origin(1), 0f);
        assertEquals(2840f, paper.origin(2), 0f);
        // Screen y of a paper point is origin-local in the slice bitmap plus
        // (paperOrigin − scroll). Both sides of the mark share that rule.
        float scroll = 700f;
        float paperY = 1500f;
        float surfaceFromSprite = paperY - scroll;
        float surfaceFromBase = (paper.origin(1) - scroll) + (paperY - paper.origin(1));
        assertEquals("sprite and punched slice base must agree at the seam",
                surfaceFromSprite, surfaceFromBase, 0.001f);
    }

    @Test
    public void lassoDragAcrossTheMarkIsOneShiftAndUndoSubtractsIt() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        InkRenderer.InkStroke stroke = line("stroke-1", 10f, 1400f, 1600f);
        TestInk.appendCovering(paper, stroke);
        String id = paper.strokes().get(0).id;

        paper.translate(List.of(id), 25f, -30f);
        InkRenderer.InkStroke moved = paper.stroke(id);
        assertEquals(id, moved.id);
        assertEquals(1, paper.strokes().size());
        assertEquals(35f, moved.points.get(0).x, 0.01f);
        assertEquals(1370f, moved.points.get(0).y, 0.01f);
        assertEquals(1570f, moved.points.get(2).y, 0.01f);

        paper.translate(List.of(id), -25f, 30f);
        InkRenderer.InkStroke back = paper.stroke(id);
        assertEquals(id, back.id);
        assertEquals(10f, back.points.get(0).x, 0.01f);
        assertEquals(1400f, back.points.get(0).y, 0.01f);
        assertEquals(1600f, back.points.get(2).y, 0.01f);
    }

    @Test
    public void tearIsTheOnlySplit() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("cross", 8f, 1400f, 1600f));
        TestInk.appendCovering(paper, line("above", 8f, 100f, 200f));
        assertEquals("pen-up does not cut a crossing stroke", 2, paper.strokes().size());

        NotebookPaper.Tear deleted = paper.tearDelete(0);
        assertEquals(1, deleted.newIds.size());
        assertNull("the inside piece left with the slice", paper.stroke(deleted.newIds.get(0)));
        InkRenderer.InkStroke stayed = paper.stroke("cross");
        assertEquals("the outside piece keeps the id", "cross", stayed.id);
        assertTrue(stayed.points.get(0).y < 1420f);
        assertTrue("delete closes the gap", stayed.points.get(stayed.points.size() - 1).y < 1420f);

        NotebookPaper wiped = NotebookPaper.empty(1420);
        TestInk.appendCovering(wiped, line("cross", 8f, 1300f, 1500f));
        TestInk.appendCovering(wiped, line("below", 8f, 1500f, 1600f));
        float belowBefore = wiped.stroke("below").points.get(0).y;
        NotebookPaper.Tear wipe = wiped.tearWipe(0);
        assertEquals(1, wipe.newIds.size());
        assertEquals("wipe does not move the page below", belowBefore, wiped.stroke("below").points.get(0).y, 0.01f);
        assertEquals("cross", wiped.stroke("cross").id);
    }

    @Test
    public void snapshotRestoreIsExactAfterATear() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("cross", 8f, 1400f, 1600f));
        TestInk.appendCovering(paper, line("low", 8f, 3000f, 3100f));
        byte[] log = paper.bytes();
        List<InkRenderer.InkStroke> strokes = new ArrayList<>(paper.strokes());
        NotebookPaper.State before = paper.snapshot();

        paper.tearDelete(0);
        assertEquals(2, paper.sliceCount());
        assertEquals("tear closed the gap", 3000f - 1420f, paper.stroke("low").points.get(0).y, 0.01f);

        paper.restore(before);
        assertEquals(3, paper.sliceCount());
        assertEquals("same stroke objects, same order", strokes, paper.strokes());
        assertArrayEquals("same log bytes — nothing to flush", log, paper.bytes());
        assertEquals(2, paper.lastInkedSlice());
    }

    @Test
    public void aMoveThatFailsMidwayLeavesBothPapersUntouched() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("above", 8f, 100f, 200f));
        TestInk.appendCovering(paper, line("poison", 8f, 1500f, 1600f));
        TestInk.appendCovering(paper, line("low", 8f, 3000f, 3100f));
        // A null point throws inside cut(), after nothing and before everything.
        paper.stroke("poison").points.add(null);
        byte[] log = paper.bytes();
        List<InkRenderer.InkStroke> strokes = new ArrayList<>(paper.strokes());
        NotebookPaper dest = NotebookPaper.empty(1420);
        TestInk.appendCovering(dest, line("already", 1f, 10f, 20f));
        byte[] destLog = dest.bytes();

        try {
            paper.tearMoveAfter(1, dest, 0);
            fail("poisoned stroke must fail the move");
        } catch (RuntimeException expected) {
            // both papers intact
        }
        assertEquals(3, paper.sliceCount());
        assertEquals(strokes, paper.strokes());
        assertArrayEquals(log, paper.bytes());
        assertArrayEquals(destLog, dest.bytes());
        assertEquals(1, dest.sliceCount());
    }

    @Test
    public void moveCutsOnlyTheCrossingStrokeAndKeepsIdsOnTheRest() {
        NotebookPaper source = NotebookPaper.empty(1420);
        TestInk.appendCovering(source, line("cross", 4f, 1400f, 1500f));
        TestInk.appendCovering(source, line("low", 4f, 2000f, 2100f));
        NotebookPaper dest = NotebookPaper.empty(1420);
        TestInk.appendCovering(dest, line("already", 1f, 10f, 20f));

        // Id-preserving Move spine (same as placePageBefore → tearMove*).
        NotebookPaper.Tear moved = source.tearMoveAfter(0, dest, dest.sliceCount() - 1);
        assertEquals(1, moved.newIds.size());
        assertNotEquals("cross", moved.newIds.get(0));
        assertEquals("cross", source.stroke("cross").id);
        assertTrue(source.stroke("low").points.get(0).y < 1420f);
        boolean foundNew = false;
        for (InkRenderer.InkStroke stroke : dest.strokes()) {
            if (stroke.id.equals(moved.newIds.get(0))) {
                foundNew = true;
            }
        }
        assertTrue(foundNew);
        assertEquals("already", dest.strokes().get(0).id);
    }

    @Test
    public void aPullReplacesTheWholeLogAndCannotLeaveHalfAStroke() throws Exception {
        NotebookPaper local = NotebookPaper.empty(1420);
        TestInk.appendCovering(local, line("cross", 3f, 1400f, 1800f));
        assertEquals(3, local.stroke("cross").points.size());

        NotebookPaper remote = NotebookPaper.empty(1680);
        TestInk.appendCovering(remote, line("other", 9f, 10f, 40f));
        TestInk.appendCovering(remote, line("second", 9f, 1700f, 1900f));

        NotebookPaper pulled = NotebookPaper.replay(remote.bytes());
        assertNull(pulled.stroke("cross"));
        assertEquals(2, pulled.strokes().size());
        assertEquals(3, pulled.stroke("second").points.size());
        assertEquals(1700f, pulled.stroke("second").points.get(0).y, 0.01f);
        assertEquals(1900f, pulled.stroke("second").points.get(2).y, 0.01f);
        assertEquals(1680, pulled.sliceHeight);
    }

    @Test
    public void appendDoesNotRewriteEarlierBytes() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("first", 1f, 10f, 20f));
        byte[] before = paper.bytes();
        TestInk.appendCovering(paper, line("second", 1f, 30f, 40f));
        byte[] after = paper.bytes();
        assertTrue(after.length > before.length);
        byte[] prefix = new byte[before.length];
        System.arraycopy(after, 0, prefix, 0, before.length);
        assertArrayEquals(before, prefix);

        NotebookPaper read = NotebookPaper.replay(after);
        assertEquals(2, read.strokes().size());
        assertEquals("first", read.strokes().get(0).id);
        assertEquals("second", read.strokes().get(1).id);
    }

    @Test
    public void eraserDeletesTheWholeCrossingStroke() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        TestInk.appendCovering(paper, line("cross", 5f, 1410f, 1430f));
        TestInk.appendCovering(paper, line("other", 5f, 10f, 20f));
        paper.deleteIds(List.of("cross"));
        assertNull(paper.stroke("cross"));
        assertEquals("other", paper.stroke("other").id);
    }

    @Test
    public void denseLassoTranslateStaysFastAndKeepsLastInked() {
        NotebookPaper paper = NotebookPaper.empty(1420);
        ArrayList<String> move = new ArrayList<>();
        for (int i = 0; i < 800; i++) {
            float y0 = 20f + (i % 40) * 30f;
            InkRenderer.InkStroke stroke = line("s" + i, 8f + (i % 10), y0, y0 + 40f);
            TestInk.appendCovering(paper, stroke);
            if (i < 120) {
                move.add(stroke.id);
            }
        }
        // Far pages: more strokes so refreshLastInked would be costly if it walked points.
        for (int i = 0; i < 400; i++) {
            float y0 = 5000f + i * 4f;
            TestInk.appendCovering(paper, line("far" + i, 4f, y0, y0 + 20f));
        }
        int lastBefore = paper.lastInkedSlice();

        long t0 = System.nanoTime();
        paper.translate(move, 12f, 18f);
        long ms = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue("dense translate took " + ms + "ms", ms < 80);
        assertEquals(20f + 18f, paper.stroke("s0").points.get(0).y, 0.01f);
        assertEquals(lastBefore, paper.lastInkedSlice());
        assertEquals(8f + 12f, paper.stroke("s0").points.get(0).x, 0.01f);
        assertEquals(20f, paper.stroke("s200").points.get(0).y, 0.01f);
    }

    /**
     * v70 routed {@code trimTail} through an empty Y-index during {@code replay},
     * so any log with a tear collapsed to 0 slices and Scratchpad opened as 1/1.
     * Replay after tear must keep the same slice count and stroke ids as live paper.
     */
    @Test
    public void replayAfterTearKeepsSliceCountMatchingLivePaper() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(400);
        TestInk.appendCovering(paper, line("p0", 10f, 20f, 40f));
        TestInk.appendCovering(paper, line("p1", 10f, 420f, 440f));
        TestInk.appendCovering(paper, line("p2", 10f, 820f, 840f));
        assertEquals(3, paper.sliceCount());
        paper.tearDelete(1);
        assertEquals("live tear leaves inked slices + no empty tail", 2, paper.sliceCount());
        assertEquals("p0", paper.stroke("p0").id);
        assertEquals("p2", paper.stroke("p2").id);
        assertNull(paper.stroke("p1"));

        NotebookPaper again = NotebookPaper.replay(paper.bytes());
        assertEquals("replay must not strip slices via trimTail", paper.sliceCount(), again.sliceCount());
        assertEquals(paper.strokes().size(), again.strokes().size());
        assertEquals("p0", again.stroke("p0").id);
        assertEquals("p2", again.stroke("p2").id);
        assertTrue(again.containsInk(0));
        assertTrue(again.containsInk(1));
    }

    /** Truncated header id must throw IOException — not BufferUnderflowException. */
    @Test
    public void replayTruncatedSliceIdThrowsIoException() {
        // empty() has sliceCount=0 (12-byte header). Build a 1-slice header then chop the id.
        ByteBuffer buf = ByteBuffer.allocate(64).order(ByteOrder.BIG_ENDIAN);
        buf.put((byte) 'Z').put((byte) 'D').put((byte) 'L').put((byte) 1);
        buf.putInt(200);
        buf.putInt(1);
        buf.putInt(200);
        buf.putShort((short) 36);
        buf.put(new byte[]{1, 2, 3, 4}); // claim 36-byte id, write 4
        byte[] truncated = Arrays.copyOf(buf.array(), buf.position());
        try {
            NotebookPaper.replay(truncated);
            fail("expected IOException");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("corrupt")
                    || e.getMessage().contains("truncated"));
        }
    }

    /**
     * Corrupt APPEND with an absurd point count must heal by keeping the good
     * prefix — not OOM and not fail the whole notebook.
     */
    @Test
    public void replayAbsurdStrokePointCountKeepsPrefix() throws Exception {
        NotebookPaper paper = NotebookPaper.empty(200);
        paper.appendStroke(line("keep-me", 4f, 10f, 20f));
        byte[] base = paper.bytes();
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(payload);
        byte[] id = "deadbeef-dead-dead-dead-deadbeefdead".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeShort(id.length);
        out.write(id);
        out.writeInt(50_000_000);
        out.writeLong(1_000L);
        byte[] body = payload.toByteArray();
        ByteBuffer record = ByteBuffer.allocate(5 + body.length).order(ByteOrder.BIG_ENDIAN);
        record.put((byte) 1);
        record.putInt(body.length);
        record.put(body);
        byte[] corrupt = new byte[base.length + record.position()];
        System.arraycopy(base, 0, corrupt, 0, base.length);
        System.arraycopy(record.array(), 0, corrupt, base.length, record.position());
        NotebookPaper healed = NotebookPaper.replay(corrupt);
        assertEquals(1, healed.strokes().size());
        assertEquals("keep-me", healed.strokes().get(0).id);
        assertTrue(healed.bytes().length <= base.length);
    }

    @Test
    public void paperDigestIsTheLogIdentity() throws Exception {
        NotebookPaper source = NotebookPaper.empty(800);
        TestInk.appendCovering(source, line("a", 40f, 10f, 90f), "p0");
        byte[] bytes = source.bytes();
        String hash = InkFileStore.sha256(bytes);

        // Whole log: replay keeps the caller's array, so the paper's digest is the check.
        NotebookPaper whole = NotebookPaper.replay(bytes);
        assertTrue(whole.acceptsHash(bytes, hash));
        assertFalse(whole.acceptsHash(bytes, InkFileStore.sha256(new byte[] {1})));
        assertEquals(hash, whole.logSha256());
        whole.releaseLog(bytes.length);
        assertEquals("released prefix keeps the identity", hash, whole.logSha256());
        assertTrue(whole.logIs(bytes.length, hash));

        // An append moves the digest by the new record only.
        NotebookPaper grown = NotebookPaper.replay(bytes);
        assertTrue(grown.acceptsHash(bytes, hash));
        TestInk.appendCovering(grown, line("b", 60f, 10f, 90f), "p0");
        assertEquals(InkFileStore.sha256(grown.bytes()), grown.logSha256());

        // Torn tail: the paper heals to a shorter copy, but the bytes to be written are what is hashed.
        byte[] torn = Arrays.copyOf(bytes, bytes.length + 3);
        String tornHash = InkFileStore.sha256(torn);
        NotebookPaper healed = NotebookPaper.replay(torn);
        assertTrue(healed.acceptsHash(torn, tornHash));
        assertFalse(healed.acceptsHash(torn, hash));
        assertEquals("healed paper names its own prefix", hash, healed.logSha256());
    }
}
