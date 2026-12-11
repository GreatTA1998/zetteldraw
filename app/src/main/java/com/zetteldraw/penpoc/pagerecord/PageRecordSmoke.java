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
            File videoSession = PageRecordPaths.sessionDir(app, "smoke-video");
            PageVideoExporter.Result video = PageVideoExporter.export(
                    new PageVideoExporter.Request(strokes, 800, 600, 0f, videoSession, root));
            File animSession = PageRecordPaths.sessionDir(app, "smoke-anim");
            PageAnimationExporter.Result anim = PageAnimationExporter.export(
                    new PageVideoExporter.Request(strokes, 800, 600, 0f, animSession, root));
            String msg = "video=" + video.mp4.getAbsolutePath()
                    + " bytes=" + video.mp4.length()
                    + " synthAudio=" + video.syntheticAudio
                    + " anim=" + anim.mp4.getAbsolutePath()
                    + " bytes=" + anim.mp4.length();
            Log.i(TAG, msg);
            return PageRecordState.done(video.mp4, true);
        }).phase == PageRecordState.Phase.DONE
                ? "ok"
                : "failed";
    }

    /** In-memory strokes only — never appended to NotebookPaper. */
    static List<InkRenderer.InkStroke> sampleStrokes() {
        ArrayList<InkRenderer.InkStroke> out = new ArrayList<>();
        out.add(line(40f, 80f, 1_000L, 12));
        out.add(line(60f, 200f, 1_400L, 16));
        out.add(line(120f, 320f, 2_000L, 10));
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
