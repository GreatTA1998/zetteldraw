package com.zetteldraw.penpoc;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * Device-local chrome size. Text grows more than spacing: {@code fontScale}
 * and a slight {@code densityDpi} nudge for Large/Larger. {@link Size#NORMAL}
 * is an identity wrap — same Configuration as the base context, matching the
 * pre-UiScale UI. Not synced / not in {@code .zdl}. Ink page space stays on
 * unscaled pixels — see {@link CanvasActivity} page gap + drawing-area width.
 */
public final class UiScale {
    public enum Size {
        /** Pre-scaling chrome: no Configuration override. */
        NORMAL("normal", 1f, 1f),
        /** Readable text bump; density barely moves so bars still fit. */
        LARGE("large", 1.18f, 1.04f),
        /** Stronger text; light density so Go 7 chrome still fits. */
        LARGER("larger", 1.32f, 1.08f);

        final String key;
        final float font;
        final float density;

        Size(String key, float font, float density) {
            this.key = key;
            this.font = font;
            this.density = density;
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

    public static float fontFactor(Size size) {
        return size.font;
    }

    public static float densityFactor(Size size) {
        return size.density;
    }

    /** Activity base context: Normal is a no-op; else font + light density. */
    public static Context wrap(Context base) {
        Size size = load(base);
        if (size == Size.NORMAL) {
            return base;
        }
        Configuration cfg = new Configuration(base.getResources().getConfiguration());
        cfg.fontScale = cfg.fontScale * size.font;
        int dpi = base.getResources().getDisplayMetrics().densityDpi;
        cfg.densityDpi = Math.max(1, Math.round(dpi * size.density));
        return base.createConfigurationContext(cfg);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
