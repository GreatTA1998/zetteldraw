package com.zetteldraw.penpoc.pagerecord;

import java.io.File;

/**
 * Named explicit session state for page recording. Failures stay here — they
 * never propagate into notebook / ink mutation paths.
 */
public final class PageRecordState {
    public enum Phase {
        IDLE,
        EXPORTING,
        DONE,
        FAILED
    }

    public final Phase phase;
    public final File outputMp4;
    public final String message;
    /** True when video used a generated tone track instead of a mic capture. */
    public final boolean syntheticAudio;

    private PageRecordState(Phase phase, File outputMp4, String message, boolean syntheticAudio) {
        this.phase = phase;
        this.outputMp4 = outputMp4;
        this.message = message;
        this.syntheticAudio = syntheticAudio;
    }

    public static PageRecordState idle() {
        return new PageRecordState(Phase.IDLE, null, null, false);
    }

    public static PageRecordState exporting() {
        return new PageRecordState(Phase.EXPORTING, null, null, false);
    }

    public static PageRecordState done(File mp4, boolean syntheticAudio) {
        return new PageRecordState(Phase.DONE, mp4, null, syntheticAudio);
    }

    public static PageRecordState failed(String message) {
        return new PageRecordState(Phase.FAILED, null, message == null ? "failed" : message, false);
    }
}
