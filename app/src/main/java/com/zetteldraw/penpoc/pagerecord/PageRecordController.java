package com.zetteldraw.penpoc.pagerecord;

import android.content.Context;

import com.zetteldraw.penpoc.InkRenderer;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * UI-facing entry for one-shot page export. Snapshots strokes on the caller
 * thread; all encode work is read-only on that snapshot. Never holds paper /
 * repository references.
 */
public final class PageRecordController {
    private final AtomicReference<PageRecordState> state = new AtomicReference<>(PageRecordState.idle());

    public PageRecordState state() {
        return state.get();
    }

    /**
     * Export stroke-replay MP4; muxes live-session mic when present. Safe off
     * the main thread. Isolates all failures.
     */
    public PageRecordState exportPage(Context context, List<InkRenderer.InkStroke> strokes,
            int pageWidth, int pageHeight, float paperOrigin) {
        state.set(PageRecordState.exporting());
        Context app = context.getApplicationContext();
        PageRecordState next = PageRecordGate.runIsolated(() -> {
            File root = PageRecordPaths.root(app);
            if (!root.isDirectory() && !root.mkdirs()) {
                return PageRecordState.failed("page-record root");
            }
            PageRecordSession live = PageRecordSession.get();
            File session;
            File mic = null;
            long wall0 = 0L;
            long wall1 = 0L;
            if (live.phase == PageRecordSession.Phase.STOPPED && live.sessionDir != null) {
                session = live.sessionDir;
                PageRecordPaths.ensureUnderRoot(root, session);
                mic = live.audioAac;
                wall0 = live.wallStartMs;
                wall1 = live.wallEndMs;
            } else {
                session = PageRecordPaths.sessionDir(app, UUID.randomUUID().toString());
            }
            PageVideoExporter.Result result = PageVideoExporter.export(
                    new PageVideoExporter.Request(strokes, pageWidth, pageHeight, paperOrigin,
                            session, root, mic, wall0, wall1));
            PageRecordSession.clear();
            return PageRecordState.done(result.mp4, result.micAudio);
        });
        state.set(next);
        return next;
    }

    /** Silent stroke-by-stroke animation MP4 (DoodleAnimation-style). */
    public PageRecordState exportAnimation(Context context, List<InkRenderer.InkStroke> strokes,
            int pageWidth, int pageHeight, float paperOrigin) {
        state.set(PageRecordState.exporting());
        Context app = context.getApplicationContext();
        PageRecordState next = PageRecordGate.runIsolated(() -> {
            File root = PageRecordPaths.root(app);
            if (!root.isDirectory() && !root.mkdirs()) {
                return PageRecordState.failed("page-record root");
            }
            File session = PageRecordPaths.sessionDir(app, UUID.randomUUID().toString());
            PageAnimationExporter.Result result = PageAnimationExporter.export(
                    new PageVideoExporter.Request(strokes, pageWidth, pageHeight, paperOrigin,
                            session, root));
            return PageRecordState.done(result.mp4, false);
        });
        state.set(next);
        return next;
    }
}
