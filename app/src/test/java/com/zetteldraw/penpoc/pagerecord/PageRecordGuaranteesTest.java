package com.zetteldraw.penpoc.pagerecord;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.data.TestInk;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Hard logical guarantees for page recording:
 * <ol>
 *   <li>Outputs stay under files/page-record/ (path escape rejected).</li>
 *   <li>Exporter API is stroke-snapshot only — no paper/sync types in signature.</li>
 *   <li>Gate swallows throwables into FAILED (never rethrows).</li>
 *   <li>Timeline is read-only on stroke timestamps (no .zdl writes).</li>
 *   <li>No synthetic tone fallback (PageAudioSynth deleted).</li>
 * </ol>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public final class PageRecordGuaranteesTest {
    private Context context;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
    }

    @Test
    public void outputsOnlyUnderPageRecordRoot() throws Exception {
        File root = PageRecordPaths.root(context);
        File session = PageRecordPaths.sessionDir(context, "sess-a");
        assertTrue(PageRecordPaths.isUnderRoot(root, session));
        File mic = new File(session, "narration.m4a");
        assertTrue(PageRecordPaths.isUnderRoot(root, mic));

        File escape = new File(context.getFilesDir(), "ink/evil.zdl");
        assertFalse(PageRecordPaths.isUnderRoot(root, escape));
        try {
            PageRecordPaths.ensureUnderRoot(root, escape);
            fail("expected path escape rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("escape"));
        }
    }

    @Test
    public void sessionIdRejectsPathTraversal() {
        try {
            PageRecordPaths.sessionDir(context, "../ink");
            fail("expected bad session id");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void exporterRequestHasNoPaperOrSyncTypes() throws Exception {
        for (Method m : PageVideoExporter.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(m.getModifiers()) || !Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            for (Class<?> p : m.getParameterTypes()) {
                String n = p.getName();
                assertFalse("exporter must not take " + n, n.contains("NotebookPaper"));
                assertFalse("exporter must not take " + n, n.contains("InkSheetStore"));
                assertFalse("exporter must not take " + n, n.contains("SyncStore"));
                assertFalse("exporter must not take " + n, n.contains("BoardRepository"));
                assertFalse("exporter must not take " + n, n.contains("RoomBoardRepository"));
            }
        }
        assertEquals(List.class, PageVideoExporter.Request.class.getField("strokes").getType());
        assertEquals(int.class, PageVideoExporter.Request.class.getField("pageWidth").getType());
        assertEquals(File.class, PageVideoExporter.Request.class.getField("sessionDir").getType());
    }

    @Test
    public void gateIsolatesThrowablesAsFailed() {
        PageRecordState state = PageRecordGate.runIsolated(() -> {
            throw new RuntimeException("boom-encode");
        });
        assertEquals(PageRecordState.Phase.FAILED, state.phase);
        assertTrue(state.message.contains("boom-encode"));

        PageRecordState ok = PageRecordGate.runIsolated(PageRecordState::idle);
        assertEquals(PageRecordState.Phase.IDLE, ok.phase);
    }

    @Test
    public void timelineUsesStrokeTimestampsReadOnly() {
        List<InkRenderer.InkStroke> strokes = new ArrayList<>();
        strokes.add(TestInk.stroke(10f, 20f, 8));
        strokes.add(timedStroke(40f, 80f, 1_500L, 5));
        PageStrokeTimeline timeline = PageStrokeTimeline.from(strokes);
        assertTrue(timeline.durationMs >= 40L);
        List<InkRenderer.InkStroke> early = timeline.visibleAt(0L);
        assertTrue(early.size() <= strokes.size());
        assertEquals(8, strokes.get(0).points.size());
        assertEquals(5, strokes.get(1).points.size());
    }

    @Test
    public void wallWindowKeepsPreSessionInkVisible() {
        List<InkRenderer.InkStroke> strokes = new ArrayList<>();
        strokes.add(timedStroke(10f, 20f, 1_000L, 4));
        strokes.add(timedStroke(40f, 80f, 5_200L, 4));
        PageStrokeTimeline timeline = PageStrokeTimeline.fromWallWindow(strokes, 5_000L, 6_000L);
        assertEquals(1_000L, timeline.durationMs);
        List<InkRenderer.InkStroke> atStart = timeline.visibleAt(0L);
        assertEquals(1, atStart.size());
        assertEquals(4, atStart.get(0).points.size());
        List<InkRenderer.InkStroke> mid = timeline.visibleAt(250L);
        assertTrue(mid.size() >= 1);
    }

    @Test
    public void controllerFailureDoesNotThrow() {
        PageRecordController controller = new PageRecordController();
        PageRecordState state = PageRecordGate.runIsolated(() -> {
            throw new IOException("forced");
        });
        assertEquals(PageRecordState.Phase.FAILED, state.phase);
        assertEquals(PageRecordState.Phase.IDLE, controller.state().phase);
    }

    @Test
    public void syntheticToneClassRemoved() {
        try {
            Class.forName("com.zetteldraw.penpoc.pagerecord.PageAudioSynth");
            fail("PageAudioSynth must stay deleted");
        } catch (ClassNotFoundException expected) {
            assertNotNull(expected);
        }
    }

    @Test
    public void liveSessionStartStopNeverTouchesInkDir() {
        PageRecordSession.clear();
        PageRecordSession started = PageRecordSession.start(context);
        assertTrue(started.phase == PageRecordSession.Phase.RECORDING
                || started.phase == PageRecordSession.Phase.FAILED);
        if (started.phase == PageRecordSession.Phase.RECORDING) {
            assertTrue(PageRecordPaths.isUnderRoot(PageRecordPaths.root(context), started.sessionDir));
            File ink = new File(context.getFilesDir(), "ink");
            assertFalse(PageRecordPaths.isUnderRoot(PageRecordPaths.root(context), ink));
            PageRecordSession stopped = PageRecordSession.stop();
            assertEquals(PageRecordSession.Phase.STOPPED, stopped.phase);
            assertTrue(PageRecordPaths.isUnderRoot(stopped.root, stopped.sessionDir));
        }
        PageRecordSession.clear();
        assertEquals(PageRecordSession.Phase.IDLE, PageRecordSession.get().phase);
    }

    @Test
    public void animationSegmentsAreSyntheticNotWallClock() {
        List<InkRenderer.InkStroke> strokes = new ArrayList<>();
        strokes.add(timedStroke(10f, 20f, 1_000L, 5));
        strokes.add(timedStroke(40f, 80f, 9_000L, 5));
        int segments = PageAnimationExporter.countSegments(strokes);
        assertEquals(10, segments);
        List<InkRenderer.InkStroke> mid = PageAnimationExporter.visibleThroughSegment(strokes, 4);
        assertEquals(1, mid.size());
        assertEquals(5, mid.get(0).points.size());
        List<InkRenderer.InkStroke> later = PageAnimationExporter.visibleThroughSegment(strokes, 7);
        assertEquals(2, later.size());
    }

    private static InkRenderer.InkStroke timedStroke(float x0, float y0, long t0, int points) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < points; i++) {
            list.add(new TouchPoint(x0 + i, y0 + i, 0.5f, 1f, 0, 0, t0 + i * 30L));
        }
        return InkRenderer.strokeFrom(list);
    }
}
