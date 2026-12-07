package com.classroom.liteboard.ui;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import com.classroom.liteboard.model.CanvasPattern;

/**
 * Procedural zero-bitmap pattern renderer with cached FloatArray buffers per (width, height).
 * Supports RULED (~40dp horizontal spacing), DOT_GRID (~32dp spacing, ~2dp radius), and
 * GRAPH (static 4-quadrant Cartesian graph centered at (W/2, H/2) with double-headed arrows
 * <----> at all 4 axis ends, symmetric outward square grid, and unlabeled perpendicular ticks).
 * Auto-adjusts contrast for light vs. dark slide backgrounds.
 */
public final class PatternRenderer {
    private static final Paint RULED_PAINT = new Paint();
    private static final Paint DOT_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint GRAPH_GRID_PAINT = new Paint();
    private static final Paint GRAPH_AXIS_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint GRAPH_TICK_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);

    private static int cachedW = -1;
    private static int cachedH = -1;
    private static float cachedDensity = -1f;

    private static float[] ruledLines;
    private static float[] dotPoints;
    private static float dotRadiusPx = 4f;

    private static float[] graphMinorLines;
    private static float[] graphAxisLines;
    private static float[] graphTickLines;

    static {
        RULED_PAINT.setStyle(Paint.Style.STROKE);
        DOT_PAINT.setStyle(Paint.Style.FILL);
        GRAPH_GRID_PAINT.setStyle(Paint.Style.STROKE);
        GRAPH_AXIS_PAINT.setStyle(Paint.Style.STROKE);
        GRAPH_AXIS_PAINT.setStrokeCap(Paint.Cap.ROUND);
        GRAPH_AXIS_PAINT.setStrokeJoin(Paint.Join.ROUND);
        GRAPH_TICK_PAINT.setStyle(Paint.Style.STROKE);
        GRAPH_TICK_PAINT.setStrokeCap(Paint.Cap.ROUND);
    }

    private PatternRenderer() {}

    public static boolean isLightBackground(int color) {
        double r = Color.red(color) / 255.0;
        double g = Color.green(color) / 255.0;
        double b = Color.blue(color) / 255.0;
        // Relative luminance
        double lum = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        return lum > 0.45;
    }

    public static int resolvePatternColor(int bgColor) {
        // Light backgrounds: ~15% opacity dark gray (#26000000)
        // Dark backgrounds: ~18% opacity white (#2EFFFFFF)
        return isLightBackground(bgColor) ? 0x26000000 : 0x2EFFFFFF;
    }

    public static int resolveAxisColor(int bgColor) {
        // Slightly stronger contrast for center X/Y axes & arrows while staying subtle
        return isLightBackground(bgColor) ? 0x59111111 : 0x66FFFFFF;
    }

    public static void drawPattern(Canvas canvas, int width, int height, float density,
                                   int bgColor, CanvasPattern pattern) {
        if (canvas == null || width <= 0 || height <= 0 || pattern == null || pattern == CanvasPattern.PLAIN) {
            return;
        }
        float d = Math.max(1f, density);
        ensureBuffers(width, height, d);

        int basePatColor = resolvePatternColor(bgColor);
        int axisColor = resolveAxisColor(bgColor);

        switch (pattern) {
            case RULED:
                if (ruledLines != null && ruledLines.length > 0) {
                    RULED_PAINT.setColor(basePatColor);
                    RULED_PAINT.setStrokeWidth(Math.max(1f, 1.25f * d));
                    canvas.drawLines(ruledLines, RULED_PAINT);
                }
                break;

            case DOT_GRID:
                if (dotPoints != null && dotPoints.length > 0) {
                    DOT_PAINT.setColor(basePatColor);
                    DOT_PAINT.setStrokeWidth(dotRadiusPx * 2f);
                    canvas.drawPoints(dotPoints, DOT_PAINT);
                }
                break;

            case GRAPH:
                if (graphMinorLines != null && graphMinorLines.length > 0) {
                    GRAPH_GRID_PAINT.setColor(basePatColor);
                    GRAPH_GRID_PAINT.setStrokeWidth(Math.max(1f, 1.1f * d));
                    canvas.drawLines(graphMinorLines, GRAPH_GRID_PAINT);
                }
                if (graphTickLines != null && graphTickLines.length > 0) {
                    GRAPH_TICK_PAINT.setColor(axisColor);
                    GRAPH_TICK_PAINT.setStrokeWidth(Math.max(1.5f, 1.6f * d));
                    canvas.drawLines(graphTickLines, GRAPH_TICK_PAINT);
                }
                if (graphAxisLines != null && graphAxisLines.length > 0) {
                    GRAPH_AXIS_PAINT.setColor(axisColor);
                    GRAPH_AXIS_PAINT.setStrokeWidth(Math.max(2f, 2.4f * d));
                    canvas.drawLines(graphAxisLines, GRAPH_AXIS_PAINT);
                }
                break;

            case PLAIN:
            default:
                break;
        }
    }

    private static void ensureBuffers(int w, int h, float d) {
        if (w == cachedW && h == cachedH && Math.abs(d - cachedDensity) < 0.01f) {
            return;
        }
        cachedW = w;
        cachedH = h;
        cachedDensity = d;

        buildRuledBuffer(w, h, d);
        buildDotGridBuffer(w, h, d);
        buildStaticGraphBuffer(w, h, d);
    }

    private static void buildRuledBuffer(int w, int h, float d) {
        float stepY = Math.max(28f, 40f * d);
        int count = Math.max(0, (int) Math.floor((h - stepY * 0.5f) / stepY));
        float[] lines = new float[count * 4];
        int idx = 0;
        for (int i = 1; i <= count; i++) {
            float y = i * stepY;
            lines[idx++] = 0f;
            lines[idx++] = y;
            lines[idx++] = w;
            lines[idx++] = y;
        }
        ruledLines = lines;
    }

    private static void buildDotGridBuffer(int w, int h, float d) {
        float step = Math.max(24f, 32f * d);
        dotRadiusPx = Math.max(1.8f, 2.0f * d);
        int cols = Math.max(0, (int) Math.floor((w - step) / step));
        int rows = Math.max(0, (int) Math.floor((h - step) / step));
        float[] pts = new float[cols * rows * 2];
        int idx = 0;
        for (int r = 1; r <= rows; r++) {
            float y = r * step;
            for (int c = 1; c <= cols; c++) {
                float x = c * step;
                pts[idx++] = x;
                pts[idx++] = y;
            }
        }
        dotPoints = pts;
    }

    /**
     * Builds symmetric 4-quadrant square grid lines + center X/Y axes + 4 double-headed
     * arrows (<----->) near screen edges + unlabeled perpendicular tick marks.
     */
    private static void buildStaticGraphBuffer(int w, int h, float d) {
        float step = Math.max(24f, 32f * d);
        float cx = w * 0.5f;
        float cy = h * 0.5f;

        int halfCols = Math.max(1, (int) Math.floor((cx - step * 0.5f) / step));
        int halfRows = Math.max(1, (int) Math.floor((cy - step * 0.5f) / step));

        // Vertical grid lines left & right of center
        int vCount = halfCols * 2;
        // Horizontal grid lines above & below center
        int hCount = halfRows * 2;
        float[] grid = new float[(vCount + hCount) * 4];
        int gIdx = 0;

        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            grid[gIdx++] = x;
            grid[gIdx++] = 0f;
            grid[gIdx++] = x;
            grid[gIdx++] = h;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            grid[gIdx++] = 0f;
            grid[gIdx++] = y;
            grid[gIdx++] = w;
            grid[gIdx++] = y;
        }
        graphMinorLines = grid;

        // Unlabeled perpendicular ticks along X and Y axes
        float tickHalf = Math.max(4f, 5.5f * d);
        int tickTotal = (halfCols * 2) + (halfRows * 2);
        float[] ticks = new float[tickTotal * 4];
        int tIdx = 0;

        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            ticks[tIdx++] = x;
            ticks[tIdx++] = cy - tickHalf;
            ticks[tIdx++] = x;
            ticks[tIdx++] = cy + tickHalf;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            ticks[tIdx++] = cx - tickHalf;
            ticks[tIdx++] = y;
            ticks[tIdx++] = cx + tickHalf;
            ticks[tIdx++] = y;
        }
        graphTickLines = ticks;

        // X-axis and Y-axis with double-headed arrows (<----->) at all 4 ends
        float margin = Math.max(12f, 16f * d);
        float arrowLen = Math.max(10f, 13f * d);
        float arrowSpread = Math.max(6f, 8f * d);

        float xLeft = margin;
        float xRight = w - margin;
        float yTop = margin;
        float yBottom = h - margin;

        // Main X line (1) + Left arrowhead (2) + Right arrowhead (2)
        // + Main Y line (1) + Top arrowhead (2) + Bottom arrowhead (2) = 10 segments = 40 floats
        float[] axes = new float[10 * 4];
        int aIdx = 0;

        // X axis
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xRight; axes[aIdx++] = cy;
        // Left arrow '<'
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xLeft + arrowLen;  axes[aIdx++] = cy - arrowSpread;
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xLeft + arrowLen;  axes[aIdx++] = cy + arrowSpread;
        // Right arrow '>'
        axes[aIdx++] = xRight; axes[aIdx++] = cy; axes[aIdx++] = xRight - arrowLen; axes[aIdx++] = cy - arrowSpread;
        axes[aIdx++] = xRight; axes[aIdx++] = cy; axes[aIdx++] = xRight - arrowLen; axes[aIdx++] = cy + arrowSpread;

        // Y axis
        axes[aIdx++] = cx;     axes[aIdx++] = yTop; axes[aIdx++] = cx;     axes[aIdx++] = yBottom;
        // Top arrow '^'
        axes[aIdx++] = cx;     axes[aIdx++] = yTop; axes[aIdx++] = cx - arrowSpread; axes[aIdx++] = yTop + arrowLen;
        axes[aIdx++] = cx;     axes[aIdx++] = yTop; axes[aIdx++] = cx + arrowSpread; axes[aIdx++] = yTop + arrowLen;
        // Bottom arrow 'v'
        axes[aIdx++] = cx;     axes[aIdx++] = yBottom; axes[aIdx++] = cx - arrowSpread; axes[aIdx++] = yBottom - arrowLen;
        axes[aIdx++] = cx;     axes[aIdx++] = yBottom; axes[aIdx++] = cx + arrowSpread; axes[aIdx++] = yBottom - arrowLen;

        graphAxisLines = axes;
    }
}
