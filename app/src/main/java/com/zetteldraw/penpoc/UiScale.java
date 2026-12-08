package com.zetteldraw.penpoc;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * Device-local chrome size: one named factor scales {@link Configuration#fontScale}
 * and {@code densityDpi} together so text, spacing, and touch targets grow as one.
 * Not synced / not in {@code .zdl}. Ink page space stays on unscaled pixels — see
 * {@link CanvasActivity} page gap + drawing-area width.
 */
public final class UiScale {
    public enum Size {
        NORMAL("normal", 1f),
        LARGE("large", 1.25f),
        LARGER("larger", 1.5f);

        final String key;
        final float factor;

        Size(String key, float factor) {
            this.key = key;
            this.factor = factor;
        }

        Size next() {
            Size[] all = values();
            return all[(ordinal() + 1) % all.length];
        }

        static Size fromKey(String key) {
            for (Size s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
            return NORMAL;
        }
    }

    static final String PREFS = "canvas";
    static final String KEY = "ui_scale";

    private UiScale() {
    }

    public static Size load(Context context) {
        String key = prefs(context).getString(KEY, Size.NORMAL.key);
        return Size.fromKey(key);
    }

    /** @return true when the stored size changed */
    public static boolean save(Context context, Size size) {
        Size cur = load(context);
        if (cur == size) {
            return false;
        }
        prefs(context).edit().putString(KEY, size.key).apply();
        return true;
    }

    public static float factor(Size size) {
        return size.factor;
    }

    public static float factor(Context context) {
        return load(context).factor;
    }

    /** Activity base context with density + fontScale multiplied by the saved size. */
    public static Context wrap(Context base) {
        float f = factor(base);
        if (f == 1f) {
            return base;
        }
        Configuration cfg = new Configuration(base.getResources().getConfiguration());
        cfg.fontScale = cfg.fontScale * f;
        int dpi = base.getResources().getDisplayMetrics().densityDpi;
        cfg.densityDpi = Math.max(1, Math.round(dpi * f));
        return base.createConfigurationContext(cfg);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
