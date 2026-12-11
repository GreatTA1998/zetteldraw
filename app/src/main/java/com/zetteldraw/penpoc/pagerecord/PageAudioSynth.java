package com.zetteldraw.penpoc.pagerecord;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Synthetic mono PCM WAV: soft tone while strokes are active, silence between.
 * Used when mic capture is unavailable (emulator / no RECORD_AUDIO). Sidecar
 * only — never written into .zdl.
 */
public final class PageAudioSynth {
    public static final int SAMPLE_RATE = 16_000;

    private PageAudioSynth() {
    }

    public static File writeWav(File sessionDir, String name, PageStrokeTimeline timeline)
            throws IOException {
        File out = new File(sessionDir, name);
        PageRecordPaths.ensureUnderRoot(sessionDir, out);
        long durationMs = Math.max(200L, timeline.durationMs);
        int totalSamples = (int) (durationMs * SAMPLE_RATE / 1000L);
        try (FileOutputStream fos = new FileOutputStream(out);
                DataOutputStream dos = new DataOutputStream(fos)) {
            writeWavHeader(dos, totalSamples);
            double phase = 0.0;
            double step = 2.0 * Math.PI * 660.0 / SAMPLE_RATE;
            for (int i = 0; i < totalSamples; i++) {
                long tMs = i * 1000L / SAMPLE_RATE;
                short sample = 0;
                if (timeline.strokeActiveAt(tMs)) {
                    sample = (short) (Math.sin(phase) * 12_000);
                    phase += step;
                } else {
                    phase = 0.0;
                }
                dos.writeByte(sample & 0xff);
                dos.writeByte((sample >> 8) & 0xff);
            }
        }
        return out;
    }

    private static void writeWavHeader(DataOutputStream dos, int totalSamples) throws IOException {
        int dataBytes = totalSamples * 2;
        dos.writeBytes("RIFF");
        dos.writeInt(Integer.reverseBytes(36 + dataBytes));
        dos.writeBytes("WAVEfmt ");
        dos.writeInt(Integer.reverseBytes(16));
        dos.writeShort(Short.reverseBytes((short) 1));
        dos.writeShort(Short.reverseBytes((short) 1));
        dos.writeInt(Integer.reverseBytes(SAMPLE_RATE));
        dos.writeInt(Integer.reverseBytes(SAMPLE_RATE * 2));
        dos.writeShort(Short.reverseBytes((short) 2));
        dos.writeShort(Short.reverseBytes((short) 16));
        dos.writeBytes("data");
        dos.writeInt(Integer.reverseBytes(dataBytes));
    }
}
