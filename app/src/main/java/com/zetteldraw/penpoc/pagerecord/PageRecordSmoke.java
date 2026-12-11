package com.zetteldraw.penpoc.pagerecord;

import android.content.Context;
import android.util.Log;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.BuildConfig;
import com.zetteldraw.penpoc.InkRenderer;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Debug-only end-to-end smoke: synthetic strokes (never written to .zdl) →
 * DoodleVideo MP4 + DoodleAnimation MP4 under page-record/. Invoked via
 * {@code am start … --ez zd_page_record_smoke true}.
 *
 * <p>When RECORD_AUDIO is granted, briefly opens a live mic session so the
 * video path remuxes a real AAC track (may be silence on emulator).
 */
public final class PageRecordSmoke {
    private static final String TAG = "zd-page-record-smoke";

    private PageRecordSmoke() {
    }

    public static String run(Context context) {
        if (!BuildConfig.DEBUG) {
            return "refused: not debug";
        }
        return PageRecordGate.runIsolated(() -> {
            Context app = context.getApplicationContext();
            List<InkRenderer.InkStroke> strokes = sampleStrokes();
            File root = PageRecordPaths.root(app);
            if (!root.isDirectory() && !root.mkdirs()) {
                return PageRecordState.failed("root");
            }

            PageRecordSession.clear();
            PageRecordSession.start(app);
            try {
                Thread.sleep(700L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            PageRecordSession stopped = PageRecordSession.stop();
            File videoSession = stopped.sessionDir != null
                    ? stopped.sessionDir
                    : PageRecordPaths.sessionDir(app, "smoke-video");
            File mic = stopped.audioAac;
            long wall0 = stopped.wallStartMs;
            long wall1 = stopped.wallEndMs;
            // Host may push files/page-record/inject-narration.m4a (emulator -no-audio).
            File inject = new File(root, "inject-narration.m4a");
            if ((mic == null || !mic.isFile()) && inject.isFile() && inject.length() > 0) {
                PageRecordPaths.ensureUnderRoot(root, inject);
                mic = inject;
                if (wall1 <= wall0) {
                    wall0 = System.currentTimeMillis() - 1000L;
                    wall1 = System.currentTimeMillis();
                }
            }
            PageVideoExporter.Result video = PageVideoExporter.export(
                    new PageVideoExporter.Request(strokes, 800, 600, 0f, videoSession, root,
                            mic, wall0, wall1));
            PageRecordSession.clear();

            File animSession = PageRecordPaths.sessionDir(app, "smoke-anim");
            PageAnimationExporter.Result anim = PageAnimationExporter.export(
                    new PageVideoExporter.Request(strokes, 800, 600, 0f, animSession, root));
            String msg = "video=" + video.mp4.getAbsolutePath()
                    + " bytes=" + video.mp4.length()
                    + " micAudio=" + video.micAudio
                    + " anim=" + anim.mp4.getAbsolutePath()
                    + " bytes=" + anim.mp4.length();
            Log.i(TAG, msg);
            return PageRecordState.done(video.mp4, video.micAudio);
        }).phase == PageRecordState.Phase.DONE
                ? "ok"
                : "failed";
    }

    /** In-memory strokes only — never appended to NotebookPaper. */
    static List<InkRenderer.InkStroke> sampleStrokes() {
        ArrayList<InkRenderer.InkStroke> out = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        out.add(line(40f, 80f, t0, 12));
        out.add(line(60f, 200f, t0 + 400L, 16));
        out.add(line(120f, 320f, t0 + 900L, 10));
        return out;
    }

    private static InkRenderer.InkStroke line(float x0, float y0, long t0, int n) {
        ArrayList<TouchPoint> pts = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            pts.add(new TouchPoint(x0 + i * 8f, y0 + (i % 3) * 2f, 0.45f, 1f, 0, 0, t0 + i * 25L));
        }
        return InkRenderer.strokeFrom(pts);
    }
}
