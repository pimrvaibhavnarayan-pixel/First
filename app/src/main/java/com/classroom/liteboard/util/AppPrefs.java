package com.classroom.liteboard.util;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Ultra-lightweight (<1 KB) preference storage for teacher tool settings and customizable
 * Mon-Fri IST period times. Uses non-blocking .apply() writes off the UI critical path.
 */
public final class AppPrefs {
    private static final String PREFS = "liteboard_prefs";

    private static final String KEY_THIN_COLOR = "thin_color";
    private static final String KEY_THIN_WIDTH = "thin_width";
    private static final String KEY_THICK_COLOR = "thick_color";
    private static final String KEY_THICK_WIDTH = "thick_width";
    private static final String KEY_ERASER_SIZE = "eraser_size";
    private static final String KEY_ERASER_STROKE_MODE = "eraser_stroke_mode";
    private static final String KEY_GRID_ENABLED = "grid_enabled";
    private static final String KEY_MULTI_FINGER = "multi_finger_mode";

    // Customizable Mon-Fri IST period end times stored as minutes from midnight
    private static final String KEY_P1_MIN = "period1_min";
    private static final String KEY_P2_MIN = "period2_min";
    private static final String KEY_P3_MIN = "period3_min";
    private static final String KEY_P4_MIN = "period4_min";
    private static final String KEY_P5_MIN = "period5_min";

    // Default Mon-Fri IST period end times: 10:35, 11:15, 13:00, 14:30, 15:10
    public static final int[] DEFAULT_PERIOD_MINS = {
            10 * 60 + 35,
            11 * 60 + 15,
            13 * 60 + 0,
            14 * 60 + 30,
            15 * 60 + 10
    };

    // Thin Pen: 7 levels (1.8f thinner than old 3.0f min; 3.0f is level 2; + 5 levels above)
    public static final float[] THIN_WIDTHS = {1.8f, 3.0f, 5.0f, 7.5f, 10.5f, 14.0f, 18.0f};
    // Thick Pen: 4 levels (lowest 16.0f is visibly thicker than 3rd highest Thin Pen 10.5f)
    public static final float[] THICK_WIDTHS = {16.0f, 26.0f, 38.0f, 52.0f};
    // Area Eraser: 3 selectable sizes (Medium 48f = exact previous default circular diameter)
    public static final float[] AREA_ERASER_SIZES = {28.0f, 48.0f, 80.0f};

    public static final float DEFAULT_THIN_WIDTH = 3.0f;
    public static final float DEFAULT_THICK_WIDTH = 26.0f;
    public static final float DEFAULT_ERASER_SIZE = 48.0f;

    private AppPrefs() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int getThinColor(Context ctx) {
        return prefs(ctx).getInt(KEY_THIN_COLOR, 0xFFFFFFFF);
    }

    public static float getThinWidth(Context ctx) {
        return prefs(ctx).getFloat(KEY_THIN_WIDTH, DEFAULT_THIN_WIDTH);
    }

    public static int getThickColor(Context ctx) {
        return prefs(ctx).getInt(KEY_THICK_COLOR, 0xFFF2E21C);
    }

    public static float getThickWidth(Context ctx) {
        return prefs(ctx).getFloat(KEY_THICK_WIDTH, DEFAULT_THICK_WIDTH);
    }

    public static float getEraserSize(Context ctx) {
        return prefs(ctx).getFloat(KEY_ERASER_SIZE, DEFAULT_ERASER_SIZE);
    }

    public static boolean isEraserStrokeMode(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ERASER_STROKE_MODE, true);
    }

    public static boolean isGridEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_GRID_ENABLED, true);
    }

    public static boolean isMultiFingerMode(Context ctx) {
        return prefs(ctx).getBoolean(KEY_MULTI_FINGER, false);
    }

    public static void saveThinPen(Context ctx, int color, float width) {
        prefs(ctx).edit()
                .putInt(KEY_THIN_COLOR, color)
                .putFloat(KEY_THIN_WIDTH, width)
                .apply();
    }

    public static void saveThickPen(Context ctx, int color, float width) {
        prefs(ctx).edit()
                .putInt(KEY_THICK_COLOR, color)
                .putFloat(KEY_THICK_WIDTH, width)
                .apply();
    }

    public static void saveEraser(Context ctx, boolean strokeMode, float size) {
        prefs(ctx).edit()
                .putBoolean(KEY_ERASER_STROKE_MODE, strokeMode)
                .putFloat(KEY_ERASER_SIZE, size)
                .apply();
    }

    public static void saveGridEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_GRID_ENABLED, enabled).apply();
    }

    public static void saveMultiFingerMode(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_MULTI_FINGER, enabled).apply();
    }

    /**
     * Returns the 5 Mon-Fri IST period end times in minutes from midnight (0..1439).
     */
    public static int[] getPeriodMinutes(Context ctx) {
        SharedPreferences p = prefs(ctx);
        int[] mins = new int[5];
        mins[0] = p.getInt(KEY_P1_MIN, DEFAULT_PERIOD_MINS[0]);
        mins[1] = p.getInt(KEY_P2_MIN, DEFAULT_PERIOD_MINS[1]);
        mins[2] = p.getInt(KEY_P3_MIN, DEFAULT_PERIOD_MINS[2]);
        mins[3] = p.getInt(KEY_P4_MIN, DEFAULT_PERIOD_MINS[3]);
        mins[4] = p.getInt(KEY_P5_MIN, DEFAULT_PERIOD_MINS[4]);
        // Safety validation: ensure strictly ascending valid minutes
        for (int i = 0; i < 5; i++) {
            if (mins[i] < 60 || mins[i] > 23 * 60 + 30 || (i > 0 && mins[i] <= mins[i - 1])) {
                return DEFAULT_PERIOD_MINS.clone();
            }
        }
        return mins;
    }

    public static void savePeriodMinutes(Context ctx, int[] mins) {
        if (mins == null || mins.length != 5) return;
        prefs(ctx).edit()
                .putInt(KEY_P1_MIN, mins[0])
                .putInt(KEY_P2_MIN, mins[1])
                .putInt(KEY_P3_MIN, mins[2])
                .putInt(KEY_P4_MIN, mins[3])
                .putInt(KEY_P5_MIN, mins[4])
                .apply();
    }

    public static void resetPeriodMinutes(Context ctx) {
        savePeriodMinutes(ctx, DEFAULT_PERIOD_MINS);
    }
}
