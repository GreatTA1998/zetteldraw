package com.zetteldraw.penpoc.pagerecord;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Best-effort: encode WAV → AAC and remux with an existing H.264 MP4.
 * Failures leave the silent video + WAV sidecar intact.
 */
final class PageAvMux {
    private static final String TAG = "zd-page-record";

    private PageAvMux() {
    }

    static File remuxOrNull(File root, File sessionDir, File videoMp4, File wav) {
        try {
            PageRecordPaths.ensureUnderRoot(root, sessionDir);
            PageRecordPaths.ensureUnderRoot(root, videoMp4);
            PageRecordPaths.ensureUnderRoot(root, wav);
            File out = new File(sessionDir, "page-av-" + System.currentTimeMillis() + ".mp4");
            PageRecordPaths.ensureUnderRoot(root, out);
            remux(videoMp4, wav, out);
            if (out.isFile() && out.length() > 32) {
                Log.i(TAG, "av mux ok " + out.getAbsolutePath() + " bytes=" + out.length());
                return out;
            }
        } catch (Exception e) {
            Log.w(TAG, "av mux skipped", e);
        }
        return null;
    }

    private static void remux(File videoMp4, File wav, File out) throws IOException {
        byte[] pcm = readPcm(wav);
        MediaExtractor vex = new MediaExtractor();
        vex.setDataSource(videoMp4.getAbsolutePath());
        int vTrack = -1;
        MediaFormat vFormat = null;
        for (int i = 0; i < vex.getTrackCount(); i++) {
            MediaFormat f = vex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                vTrack = i;
                vFormat = f;
                break;
            }
        }
        if (vTrack < 0 || vFormat == null) {
            vex.release();
            throw new IOException("no video track");
        }
        vex.selectTrack(vTrack);

        MediaFormat aacFmt = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, PageAudioSynth.SAMPLE_RATE, 1);
        aacFmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aacFmt.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
        aacFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
        MediaCodec aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        aenc.configure(aacFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aenc.start();

        MediaMuxer muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int outV = muxer.addTrack(vFormat);
        // Feed a tiny silence to get output format
        MediaCodec.BufferInfo aInfo = new MediaCodec.BufferInfo();
        int outA = -1;
        boolean muxerStarted = false;
        int pcmPos = 0;
        boolean aInDone = false;
        boolean aOutDone = false;
        ByteBuffer buf = ByteBuffer.allocate(1 << 20);
        MediaCodec.BufferInfo vInfo = new MediaCodec.BufferInfo();

        // Interleave: drain some AAC until track added, then copy video, then finish AAC.
        while (!muxerStarted) {
            feedPcm(aenc, pcm, pcmPos, aInDone);
            int outIx = aenc.dequeueOutputBuffer(aInfo, 10_000);
            if (outIx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outA = muxer.addTrack(aenc.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (outIx >= 0) {
                aenc.releaseOutputBuffer(outIx, false);
            }
            if (!aInDone && pcmPos >= pcm.length) {
                aInDone = true;
            }
        }

        // Copy all video samples
        while (true) {
            vInfo.offset = 0;
            vInfo.size = vex.readSampleData(buf, 0);
            if (vInfo.size < 0) {
                break;
            }
            vInfo.presentationTimeUs = vex.getSampleTime();
            vInfo.flags = vex.getSampleFlags();
            muxer.writeSampleData(outV, buf, vInfo);
            vex.advance();
        }
        vex.release();

        // Finish AAC
        while (!aOutDone) {
            pcmPos = feedPcm(aenc, pcm, pcmPos, aInDone);
            if (!aInDone && pcmPos >= pcm.length) {
                int inIx = aenc.dequeueInputBuffer(10_000);
                if (inIx >= 0) {
                    aenc.queueInputBuffer(inIx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    aInDone = true;
                }
            }
            int outIx = aenc.dequeueOutputBuffer(aInfo, 10_000);
            if (outIx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (aInDone) {
                    // spin a bit more
                }
            } else if (outIx >= 0) {
                ByteBuffer outBuf = aenc.getOutputBuffer(outIx);
                if ((aInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    aInfo.size = 0;
                }
                if (aInfo.size > 0 && outA >= 0) {
                    outBuf.position(aInfo.offset);
                    outBuf.limit(aInfo.offset + aInfo.size);
                    muxer.writeSampleData(outA, outBuf, aInfo);
                }
                boolean eos = (aInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                aenc.releaseOutputBuffer(outIx, false);
                if (eos) {
                    aOutDone = true;
                }
            }
        }
        aenc.stop();
        aenc.release();
        muxer.stop();
        muxer.release();
    }

    private static int feedPcm(MediaCodec aenc, byte[] pcm, int pcmPos, boolean aInDone)
            throws IOException {
        if (aInDone) {
            return pcmPos;
        }
        int inIx = aenc.dequeueInputBuffer(5_000);
        if (inIx < 0) {
            return pcmPos;
        }
        ByteBuffer in = aenc.getInputBuffer(inIx);
        in.clear();
        int n = Math.min(2048, pcm.length - pcmPos);
        long pts = (pcmPos / 2L) * 1_000_000L / PageAudioSynth.SAMPLE_RATE;
        if (n <= 0) {
            aenc.queueInputBuffer(inIx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            return pcm.length;
        }
        in.put(pcm, pcmPos, n);
        aenc.queueInputBuffer(inIx, 0, n, pts, 0);
        return pcmPos + n;
    }

    private static byte[] readPcm(File wav) throws IOException {
        long len = wav.length();
        if (len < 44 || len > 8_000_000L) {
            throw new IOException("bad wav");
        }
        byte[] all = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(wav)) {
            int off = 0;
            while (off < all.length) {
                int n = in.read(all, off, all.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        }
        byte[] pcm = new byte[all.length - 44];
        System.arraycopy(all, 44, pcm, 0, pcm.length);
        return pcm;
    }
}
