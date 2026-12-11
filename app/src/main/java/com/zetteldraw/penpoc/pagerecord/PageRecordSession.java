package com.zetteldraw.penpoc.pagerecord;

import android.content.Context;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.File;
import java.util.UUID;

/**
 * Live record session: wall-clock window + optional mic AAC under
 * {@code page-record/<id>/}. Does not write ink — pen path is unchanged;
 * export snapshots strokes after stop.
 *
 * <p>Named state: IDLE → RECORDING → STOPPED (ready to export) | FAILED.
 */
public final class PageRecordSession {
    private static final String TAG = "zd-page-record";

    public enum Phase {
        IDLE,
        RECORDING,
        STOPPED,
        FAILED
    }

    public final Phase phase;
    public final String sessionId;
    public final File sessionDir;
    public final File root;
    public final File audioAac;
    public final long wallStartMs;
    public final long wallEndMs;
    public final boolean micUsed;
    public final String message;

    private static final Object LOCK = new Object();
    private static PageRecordSession current = idle();
    private static MediaRecorder liveRecorder;

    private PageRecordSession(Phase phase, String sessionId, File sessionDir, File root, File audioAac,
            long wallStartMs, long wallEndMs, boolean micUsed, String message) {
        this.phase = phase;
        this.sessionId = sessionId;
        this.sessionDir = sessionDir;
        this.root = root;
        this.audioAac = audioAac;
        this.wallStartMs = wallStartMs;
        this.wallEndMs = wallEndMs;
        this.micUsed = micUsed;
        this.message = message;
    }

    public static PageRecordSession idle() {
        return new PageRecordSession(Phase.IDLE, null, null, null, null, 0L, 0L, false, null);
    }

    private static PageRecordSession failed(String message) {
        return new PageRecordSession(Phase.FAILED, null, null, null, null, 0L, 0L, false,
                message == null ? "failed" : message);
    }

    public static PageRecordSession get() {
        synchronized (LOCK) {
            return current;
        }
    }

    public static boolean isRecording() {
        return get().phase == Phase.RECORDING;
    }

    /** Start session dir + optional mic. Mic failure → continue silent (no fake tones). */
    public static PageRecordSession start(Context context) {
        synchronized (LOCK) {
            if (current.phase == Phase.RECORDING) {
                return current;
            }
            try {
                Context app = context.getApplicationContext();
                File root = PageRecordPaths.root(app);
                if (!root.isDirectory() && !root.mkdirs()) {
                    current = failed("page-record root");
                    return current;
                }
                String id = UUID.randomUUID().toString();
                File dir = PageRecordPaths.sessionDir(app, id);
                File aac = new File(dir, "narration.m4a");
                PageRecordPaths.ensureUnderRoot(root, aac);
                long t0 = System.currentTimeMillis();
                MediaRecorder recorder = null;
                boolean mic = false;
                try {
                    recorder = new MediaRecorder();
                    recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                    recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    recorder.setAudioSamplingRate(16_000);
                    recorder.setAudioEncodingBitRate(64_000);
                    recorder.setOutputFile(aac.getAbsolutePath());
                    recorder.prepare();
                    recorder.start();
                    mic = true;
                } catch (Exception e) {
                    Log.i(TAG, "mic unavailable; recording silent video", e);
                    releaseRecorder(recorder);
                    recorder = null;
                    if (aac.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        aac.delete();
                    }
                    aac = null;
                }
                liveRecorder = recorder;
                current = new PageRecordSession(Phase.RECORDING, id, dir, root, aac, t0, 0L, mic, null);
                return current;
            } catch (Throwable t) {
                Log.w(TAG, "start failed", t);
                liveRecorder = null;
                current = failed(t.getMessage());
                return current;
            }
        }
    }

    /** Stop mic; keep session for export. Never throws. */
    public static PageRecordSession stop() {
        synchronized (LOCK) {
            if (current.phase != Phase.RECORDING) {
                return current.phase == Phase.STOPPED ? current : failed("not recording");
            }
            long t1 = System.currentTimeMillis();
            MediaRecorder recorder = liveRecorder;
            liveRecorder = null;
            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (Exception e) {
                    Log.w(TAG, "mic stop", e);
                }
                releaseRecorder(recorder);
            }
            File aac = current.audioAac;
            boolean mic = current.micUsed && aac != null && aac.isFile() && aac.length() > 0;
            if (!mic) {
                aac = null;
            }
            current = new PageRecordSession(Phase.STOPPED, current.sessionId, current.sessionDir,
                    current.root, aac, current.wallStartMs, t1, mic, null);
            return current;
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            if (liveRecorder != null) {
                releaseRecorder(liveRecorder);
                liveRecorder = null;
            }
            current = idle();
        }
    }

    private static void releaseRecorder(MediaRecorder recorder) {
        if (recorder == null) {
            return;
        }
        try {
            recorder.reset();
        } catch (Exception ignored) {
        }
        try {
            recorder.release();
        } catch (Exception ignored) {
        }
    }
}
