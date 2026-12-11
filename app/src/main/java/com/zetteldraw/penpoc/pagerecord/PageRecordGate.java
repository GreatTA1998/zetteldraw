package com.zetteldraw.penpoc.pagerecord;

import android.util.Log;

/**
 * Isolates recording failures: any Throwable becomes {@link PageRecordState#failed}
 * instead of escaping into notebook UI / ink paths.
 */
public final class PageRecordGate {
    private static final String TAG = "zd-page-record";

    public interface Work {
        PageRecordState run() throws Exception;
    }

    private PageRecordGate() {
    }

    public static PageRecordState runIsolated(Work work) {
        try {
            PageRecordState state = work.run();
            return state == null ? PageRecordState.failed("null state") : state;
        } catch (Throwable t) {
            Log.w(TAG, "recording isolated failure", t);
            String msg = t.getMessage();
            if (msg == null || msg.isEmpty()) {
                msg = t.getClass().getSimpleName();
            }
            return PageRecordState.failed(msg);
        }
    }
}
