package com.zetteldraw.penpoc.pagerecord;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.PageInkView;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * DoodleVideo-style stroke-replay → H.264 MP4. Optional mic AAC is remuxed when
 * present; otherwise the video is silent. Read-only strokes; writes under
 * page-record/.
 */
public final class PageVideoExporter {
    private static final String TAG = "zd-page-record";
    private static final String VIDEO_MIME = "video/avc";
    private static final int FPS = 8;
    private static final int BIT_RATE = 800_000;
    private static final long MAX_DURATION_MS = 20_000L;

    public static final class Request {
        public final List<InkRenderer.InkStroke> strokes;
        public final int pageWidth;
        public final int pageHeight;
        public final float paperOrigin;
        public final File sessionDir;
        public final File root;
        public final File micAudio;
        public final long wallStartMs;
        public final long wallEndMs;

        public Request(List<InkRenderer.InkStroke> strokes, int pageWidth, int pageHeight,
                float paperOrigin, File sessionDir, File root) {
            this(strokes, pageWidth, pageHeight, paperOrigin, sessionDir, root, null, 0L, 0L);
        }

        public Request(List<InkRenderer.InkStroke> strokes, int pageWidth, int pageHeight,
                float paperOrigin, File sessionDir, File root, File micAudio,
                long wallStartMs, long wallEndMs) {
            this.strokes = strokes == null ? new ArrayList<>() : new ArrayList<>(strokes);
            this.pageWidth = Math.max(2, pageWidth);
            this.pageHeight = Math.max(2, pageHeight);
            this.paperOrigin = paperOrigin;
            this.sessionDir = sessionDir;
            this.root = root;
            this.micAudio = micAudio;
            this.wallStartMs = wallStartMs;
            this.wallEndMs = wallEndMs;
        }
    }

    public static final class Result {
        public final File mp4;
        public final boolean micAudio;
        public final long durationMs;

        Result(File mp4, boolean micAudio, long durationMs) {
            this.mp4 = mp4;
            this.micAudio = micAudio;
            this.durationMs = durationMs;
        }
    }

    private PageVideoExporter() {
    }

    public static Result export(Request req) throws IOException {
        PageRecordPaths.ensureUnderRoot(req.root, req.sessionDir);
        if (!req.sessionDir.isDirectory() && !req.sessionDir.mkdirs()) {
            throw new IOException("session dir");
        }
        PageStrokeTimeline timeline = req.wallEndMs > req.wallStartMs
                ? PageStrokeTimeline.fromWallWindow(req.strokes, req.wallStartMs, req.wallEndMs)
                : PageStrokeTimeline.from(req.strokes);
        long durationMs = Math.min(MAX_DURATION_MS, Math.max(500L, timeline.durationMs));

        int width = even(Math.min(640, req.pageWidth));
        int height = even(Math.max(2, (int) (req.pageHeight * (width / (float) req.pageWidth))));
        float scale = width / (float) req.pageWidth;
        File mp4 = new File(req.sessionDir, "page-" + UUID.randomUUID() + ".mp4");
        PageRecordPaths.ensureUnderRoot(req.root, mp4);

        int colorFormat = pickYuvColorFormat();
        MediaCodec video = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        try {
            video = createVideoEncoder(width, height, colorFormat);
            muxer = new MediaMuxer(mp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frameCount = (int) Math.max(2L, (durationMs * FPS + 999) / 1000L);
            byte[] yuv = new byte[width * height * 3 / 2];
            int frameIndex = 0;
            boolean inputDone = false;
            boolean outputDone = false;
            int track = -1;

            while (!outputDone) {
                if (!inputDone) {
                    int inIx = video.dequeueInputBuffer(50_000);
                    if (inIx >= 0) {
                        long tMs = Math.min(durationMs, frameIndex * 1000L / FPS);
                        Bitmap bitmap = PageInkView.renderPaperSnapshot(
                                timeline.visibleAt(tMs), width, height, req.paperOrigin, scale);
                        try {
                            if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                                argbToI420(bitmap, yuv, width, height);
                            } else {
                                argbToNv12(bitmap, yuv, width, height);
                            }
                        } finally {
                            bitmap.recycle();
                        }
                        ByteBuffer in = video.getInputBuffer(inIx);
                        in.clear();
                        in.put(yuv);
                        long ptsUs = frameIndex * 1_000_000L / FPS;
                        int flags = 0;
                        if (frameIndex >= frameCount - 1) {
                            flags = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                            inputDone = true;
                        }
                        video.queueInputBuffer(inIx, 0, yuv.length, ptsUs, flags);
                        frameIndex++;
                    }
                }
                int outIx = video.dequeueOutputBuffer(info, 50_000);
                if (outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(video.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                } else if (outIx >= 0) {
                    ByteBuffer out = video.getOutputBuffer(outIx);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0;
                    }
                    if (muxerStarted && info.size > 0 && track >= 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        muxer.writeSampleData(track, out, info);
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    video.releaseOutputBuffer(outIx, false);
                    if (eos) {
                        outputDone = true;
                    }
                }
            }
        } catch (RuntimeException e) {
            deleteQuietly(mp4);
            throw new IOException(e);
        } finally {
            if (video != null) {
                try {
                    video.stop();
                } catch (Exception ignored) {
                }
                video.release();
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
            throw new IOException("empty mp4");
        }
        boolean mic = false;
        File finalMp4 = mp4;
        if (req.micAudio != null && req.micAudio.isFile() && req.micAudio.length() > 0) {
            PageRecordPaths.ensureUnderRoot(req.root, req.micAudio);
            File withAudio = PageAvMux.remuxOrNull(req.root, req.sessionDir, mp4, req.micAudio);
            if (withAudio != null) {
                finalMp4 = withAudio;
                mic = true;
            }
        }
        Log.i(TAG, "exported " + finalMp4.getAbsolutePath() + " bytes=" + finalMp4.length()
                + " mic=" + mic);
        return new Result(finalMp4, mic, durationMs);
    }

    private static int pickYuvColorFormat() {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            try {
                for (String type : info.getSupportedTypes()) {
                    if (!VIDEO_MIME.equalsIgnoreCase(type)) {
                        continue;
                    }
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                    for (int c : caps.colorFormats) {
                        if (c == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                                || c == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                            return c;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    }

    private static MediaCodec createVideoEncoder(int width, int height, int colorFormat)
            throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(VIDEO_MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType(VIDEO_MIME);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        return codec;
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "could not delete partial " + file);
        }
    }

    private static int even(int v) {
        return v < 2 ? 2 : (v & ~1);
    }

    public static void argbToNv12(Bitmap bitmap, byte[] out, int width, int height) {
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        int ySize = width * height;
        int uvIndex = ySize;
        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                int c = pixels[j * width + i];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                out[j * width + i] = (byte) clamp(y);
                if ((j & 1) == 0 && (i & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    out[uvIndex++] = (byte) clamp(u);
                    out[uvIndex++] = (byte) clamp(v);
                }
            }
        }
    }

    static void argbToI420(Bitmap bitmap, byte[] out, int width, int height) {
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        int ySize = width * height;
        int uIndex = ySize;
        int vIndex = ySize + ySize / 4;
        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                int c = pixels[j * width + i];
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                out[j * width + i] = (byte) clamp(y);
                if ((j & 1) == 0 && (i & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    out[uIndex++] = (byte) clamp(u);
                    out[vIndex++] = (byte) clamp(v);
                }
            }
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }
}
