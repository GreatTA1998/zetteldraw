package com.zetteldraw.penpoc.pagerecord;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.PageInkView;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * DoodleAnimation-style silent stroke replay → MP4 (no audio).
 * Timing matches blackboards.io: fixed ~10 ms per point-segment (not wall-clock
 * draw pace). Read-only on strokes; writes only under page-record/.
 */
public final class PageAnimationExporter {
    private static final String TAG = "zd-page-record";
    private static final String MIME = "video/avc";
    private static final int SEGMENT_MS = 10;
    private static final int FPS = 20;
    private static final int BIT_RATE = 900_000;
    private static final int MAX_SEGMENTS = 6_000;

    public static final class Result {
        public final File mp4;
        public final int segments;

        Result(File mp4, int segments) {
            this.mp4 = mp4;
            this.segments = segments;
        }
    }

    private PageAnimationExporter() {
    }

    public static Result export(PageVideoExporter.Request req) throws IOException {
        PageRecordPaths.ensureUnderRoot(req.root, req.sessionDir);
        if (!req.sessionDir.isDirectory() && !req.sessionDir.mkdirs()) {
            throw new IOException("session dir");
        }
        List<InkRenderer.InkStroke> strokes = req.strokes;
        int segments = Math.min(MAX_SEGMENTS, countSegments(strokes));
        if (segments < 1) {
            segments = 1;
        }
        int width = even(Math.min(720, req.pageWidth));
        int height = even(Math.max(2, (int) (req.pageHeight * (width / (float) req.pageWidth))));
        float scale = width / (float) req.pageWidth;
        File mp4 = new File(req.sessionDir, "anim-" + UUID.randomUUID() + ".mp4");
        PageRecordPaths.ensureUnderRoot(req.root, mp4);

        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        int track = -1;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            encoder = MediaCodec.createEncoderByType(MIME);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            muxer = new MediaMuxer(mp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] yuv = new byte[width * height * 3 / 2];
            // Sample frames along segment index (not every 10ms frame — keep LOC/time down).
            int frameCount = Math.max(2, Math.min(segments, 200));
            boolean inputDone = false;
            int frameIndex = 0;
            while (true) {
                if (!inputDone) {
                    int inIx = encoder.dequeueInputBuffer(10_000);
                    if (inIx >= 0) {
                        int seg = (int) ((long) frameIndex * (segments - 1) / Math.max(1, frameCount - 1));
                        List<InkRenderer.InkStroke> visible = visibleThroughSegment(strokes, seg);
                        Bitmap bitmap = PageInkView.renderPaperSnapshot(
                                visible, width, height, req.paperOrigin, scale);
                        try {
                            PageVideoExporter.argbToNv12(bitmap, yuv, width, height);
                        } finally {
                            bitmap.recycle();
                        }
                        ByteBuffer in = encoder.getInputBuffer(inIx);
                        in.clear();
                        in.put(yuv);
                        long ptsUs = frameIndex * 1_000_000L / FPS;
                        int flags = 0;
                        if (frameIndex >= frameCount - 1) {
                            flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                            inputDone = true;
                        }
                        encoder.queueInputBuffer(inIx, 0, yuv.length, ptsUs, flags);
                        frameIndex++;
                    }
                }
                int outIx = encoder.dequeueOutputBuffer(info, 10_000);
                if (outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                } else if (outIx >= 0) {
                    ByteBuffer out = encoder.getOutputBuffer(outIx);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0;
                    }
                    if (muxerStarted && info.size > 0 && track >= 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        muxer.writeSampleData(track, out, info);
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(outIx, false);
                    if (eos) {
                        break;
                    }
                } else if (inputDone && outIx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // keep draining
                }
            }
        } catch (RuntimeException e) {
            if (mp4.exists()) {
                // noinspection ResultOfMethodCallIgnored
                mp4.delete();
            }
            throw new IOException(e);
        } finally {
            if (encoder != null) {
                try {
                    encoder.stop();
                } catch (Exception ignored) {
                }
                encoder.release();
            }
            if (muxer != null) {
                try {
                    if (muxerStarted) {
                        muxer.stop();
                    }
                } catch (Exception ignored) {
                }
                muxer.release();
            }
        }
        if (!mp4.isFile() || mp4.length() < 32) {
            throw new IOException("empty animation mp4");
        }
        Log.i(TAG, "animation exported " + mp4.getAbsolutePath());
        return new Result(mp4, segments);
    }

    static int countSegments(List<InkRenderer.InkStroke> strokes) {
        int n = 0;
        for (InkRenderer.InkStroke s : strokes) {
            n += Math.max(1, s.points.size());
        }
        return n;
    }

    /** Visible strokes through global segment index (blackboards-style). */
    static List<InkRenderer.InkStroke> visibleThroughSegment(List<InkRenderer.InkStroke> strokes, int seg) {
        ArrayList<InkRenderer.InkStroke> out = new ArrayList<>();
        int cursor = 0;
        for (InkRenderer.InkStroke s : strokes) {
            int pts = Math.max(1, s.points.size());
            if (seg < cursor) {
                break;
            }
            int local = Math.min(pts, seg - cursor + 1);
            if (local >= pts) {
                out.add(s);
            } else if (local > 0) {
                ArrayList<TouchPoint> partial = new ArrayList<>(local);
                for (int i = 0; i < local; i++) {
                    partial.add(new TouchPoint(s.points.get(i)));
                }
                float[] w = s.widthCopy();
                float[] pw = new float[local];
                System.arraycopy(w, 0, pw, 0, local);
                out.add(InkRenderer.strokeWithWidths(s.id, partial, pw, s.color));
            }
            cursor += pts;
        }
        return out;
    }

    private static int even(int v) {
        return v < 2 ? 2 : (v & ~1);
    }
}
