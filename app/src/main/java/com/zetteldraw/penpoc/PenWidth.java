package com.zetteldraw.penpoc;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Pen width ticks and their device-local choice (not synced). Strokes store their
 * own per-point widths, so a choice only changes new strokes and old ones, other
 * devices and the web render unchanged. 0.50 mm is {@link InkRenderer#BASE_WIDTH_PX}.
 */
final class PenWidth {
    static final float[] MM = {0.35f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f};
    private static final float DEFAULT_MM = 0.5f;
    private static final String KEY = "pen_width_mm";

    private PenWidth() {
    }

    /** Page px of {@code tick}; the default tick is exactly the old fixed width. */
    static float px(int tick) {
        return InkRenderer.BASE_WIDTH_PX * MM[tick] / DEFAULT_MM;
    }

    /** The saved tick; nothing saved (or an old value) snaps to the nearest tick. */
    static int load(Context context) {
        float mm = prefs(context).getFloat(KEY, DEFAULT_MM);
        int best = 0;
        for (int i = 1; i < MM.length; i++) {
            if (Math.abs(MM[i] - mm) < Math.abs(MM[best] - mm)) {
                best = i;
            }
        }
        return best;
    }

    static void save(Context context, int tick) {
        prefs(context).edit().putFloat(KEY, MM[tick]).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(UiScale.PREFS, Context.MODE_PRIVATE);
    }
}
