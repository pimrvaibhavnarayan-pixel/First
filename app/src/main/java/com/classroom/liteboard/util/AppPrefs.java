package com.classroom.liteboard.util;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Ultra-lightweight (<1 KB for tool prefs) preference storage using non-blocking .apply().
 * Stores last-used Thin/Thick pen settings, eraser mode/size, grid state, writing mode,
 * and optional customized Mon-Fri IST timetable overrides.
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
    private static final String KEY_CUSTOM_TIMETABLE = "custom_timetable_v1";

    // Thin Pen: 7 levels (1.8f thinner than old 3.0f min; 3.0f is level 2; + 5 levels above)
    public static final float[] THIN_WIDTHS = {1.8f, 3.0f, 5.0f, 7.5f, 10.5f, 14.0f, 18.0f};
    // Thick Pen: 4 levels (lowest 16.0f visibly thicker than 3rd highest Thin Pen 10.5f)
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

    public static String getCustomTimetableBlob(Context ctx) {
        return prefs(ctx).getString(KEY_CUSTOM_TIMETABLE, "");
    }

    public static void saveCustomTimetableBlob(Context ctx, String blob) {
        prefs(ctx).edit().putString(KEY_CUSTOM_TIMETABLE, blob == null ? "" : blob).apply();
    }

    public static void clearCustomTimetable(Context ctx) {
        prefs(ctx).edit().remove(KEY_CUSTOM_TIMETABLE).apply();
    }
}
