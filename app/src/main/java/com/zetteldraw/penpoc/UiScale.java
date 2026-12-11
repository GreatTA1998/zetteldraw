package com.zetteldraw.penpoc;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;

/**
 * Device-local chrome size + optional bold text. Text grows more than spacing.
 * {@link Size#NORMAL} with bold off is an identity wrap (pre-UiScale UI).
 * Bold uses {@link Configuration#fontWeightAdjustment} (API 31+). Not synced /
 * not in {@code .zdl}. Ink page space stays on unscaled pixels.
 */
public final class UiScale {
    public enum Size {
        NORMAL("normal", 1f, 1f, R.string.settings_ui_size_normal),
        LARGE("large", 1.18f, 1.04f, R.string.settings_ui_size_large),
        LARGER("larger", 1.32f, 1.08f, R.string.settings_ui_size_larger),
        /** One step above Larger; density stays light so Go 7 chrome still fits. */
        LARGEST("largest", 1.45f, 1.12f, R.string.settings_ui_size_largest);

        final String key;
        final float font;
        final float density;
        final int label;

        Size(String key, float font, float density, int label) {
            this.key = key;
            this.font = font;
            this.density = density;
            this.label = label;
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

    /** Same delta Android's Bold text accessibility setting applies. */
    static final int BOLD_WEIGHT = 300;

    static final String PREFS = "canvas";
    static final String KEY = "ui_scale";
    static final String KEY_BOLD = "ui_bold";

    private UiScale() {
    }

    public static Size load(Context context) {
        return Size.fromKey(prefs(context).getString(KEY, Size.NORMAL.key));
    }

    /** @return true when the stored size changed */
    public static boolean save(Context context, Size size) {
        if (load(context) == size) {
            return false;
        }
        prefs(context).edit().putString(KEY, size.key).apply();
        return true;
    }

    public static boolean bold(Context context) {
        return prefs(context).getBoolean(KEY_BOLD, false);
    }

    /** @return true when the stored bold flag changed */
    public static boolean saveBold(Context context, boolean bold) {
        if (bold(context) == bold) {
            return false;
        }
        prefs(context).edit().putBoolean(KEY_BOLD, bold).apply();
        return true;
    }

    /**
     * Normal + bold off → same Context. Else fontScale / light densityDpi and
     * optional {@code fontWeightAdjustment}.
     */
    public static Context wrap(Context base) {
        Size size = load(base);
        boolean bold = bold(base);
        if (size == Size.NORMAL && !bold) {
            return base;
        }
        Configuration cfg = new Configuration(base.getResources().getConfiguration());
        if (size != Size.NORMAL) {
            cfg.fontScale = cfg.fontScale * size.font;
            int dpi = base.getResources().getDisplayMetrics().densityDpi;
            cfg.densityDpi = Math.max(1, Math.round(dpi * size.density));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            cfg.fontWeightAdjustment = bold
                    ? BOLD_WEIGHT
                    : Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED;
        }
        return base.createConfigurationContext(cfg);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
