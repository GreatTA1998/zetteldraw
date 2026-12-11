package com.zetteldraw.penpoc.pagerecord;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Remux H.264 MP4 video with a pre-encoded AAC narration file (MediaRecorder
 * MPEG-4 / ADTS). Failures leave the silent video intact.
 */
final class PageAvMux {
    private static final String TAG = "zd-page-record";

    private PageAvMux() {
    }

    static File remuxOrNull(File root, File sessionDir, File videoMp4, File audio) {
        try {
            PageRecordPaths.ensureUnderRoot(root, sessionDir);
            PageRecordPaths.ensureUnderRoot(root, videoMp4);
            PageRecordPaths.ensureUnderRoot(root, audio);
            File out = new File(sessionDir, "page-av-" + System.currentTimeMillis() + ".mp4");
            PageRecordPaths.ensureUnderRoot(root, out);
            remux(videoMp4, audio, out);
            if (out.isFile() && out.length() > 32) {
                Log.i(TAG, "av mux ok " + out.getAbsolutePath() + " bytes=" + out.length());
                return out;
            }
        } catch (Exception e) {
            Log.w(TAG, "av mux skipped", e);
        }
        return null;
    }

    private static void remux(File videoMp4, File audio, File out) throws IOException {
        MediaExtractor vex = new MediaExtractor();
        MediaExtractor aex = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            vex.setDataSource(videoMp4.getAbsolutePath());
            aex.setDataSource(audio.getAbsolutePath());
            int vIx = selectTrack(vex, "video/");
            int aIx = selectTrack(aex, "audio/");
            if (vIx < 0 || aIx < 0) {
                throw new IOException("missing track");
            }
            vex.selectTrack(vIx);
            aex.selectTrack(aIx);
            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int outV = muxer.addTrack(vex.getTrackFormat(vIx));
            int outA = muxer.addTrack(aex.getTrackFormat(aIx));
            muxer.start();
            copySamples(vex, muxer, outV);
            copySamples(aex, muxer, outA);
        } finally {
            vex.release();
            aex.release();
            if (muxer != null) {
                try {
                    muxer.stop();
                } catch (Exception ignored) {
                }
                muxer.release();
            }
        }
    }

    private static int selectTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static void copySamples(MediaExtractor ex, MediaMuxer muxer, int track)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(1 << 20);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            info.offset = 0;
            info.size = ex.readSampleData(buf, 0);
            if (info.size < 0) {
                return;
            }
            info.presentationTimeUs = Math.max(0L, ex.getSampleTime());
            info.flags = ex.getSampleFlags();
            muxer.writeSampleData(track, buf, info);
            ex.advance();
        }
    }
}
