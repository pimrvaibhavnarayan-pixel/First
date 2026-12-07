package com.classroom.liteboard.ui;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.CanvasStyleState;
import com.classroom.liteboard.model.ViewportTransform;
import java.util.Arrays;

/**
 * Fill-rate & memory-bandwidth optimized zero-Bitmap procedural pattern renderer:
 * - Pre-blends pattern colors into OPAQUE RGB against the active slide background so GPU
 *   renders grid/ruled/dot lines without per-pixel alpha-blending read-modify-write overhead.
 * - PLAIN + Grid ON: static full-screen grid in untransformed screen space (cached in a
 *   single float[] per viewport size) — never shifts or shrinks when fingers pan/zoom ink!
 * - RULED & DOT_GRID: world-space patterns scaling & panning smoothly with ink.
 * - GRAPH: static locked 4-quadrant Cartesian graph centered at (W/2, H/2) with double-headed
 *   arrows (<----->) at all 4 ends and unlabeled perpendicular ticks.
 */
public final class ProceduralPatternRenderer {
    public static final float GRID_STEP_VIRTUAL = 60.0f;
    public static final float RULED_STEP_VIRTUAL = 68.0f;
    public static final float DOT_STEP_VIRTUAL = 54.0f;
    public static final float DOT_RADIUS_VIRTUAL = 3.2f;

    private final Paint linePaint = new Paint();
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float[] scratchFloats = new float[2048];

    // Cached static screen-space grid buffer for PLAIN + Grid ON (zero per-frame loop!)
    private int cachedPlainW = -1;
    private int cachedPlainH = -1;
    private float[] cachedPlainGridLines;

    // Cached static screen-space buffers for locked GRAPH
    private int cachedGraphW = -1;
    private int cachedGraphH = -1;
    private float cachedGraphDensity = -1f;
    private float[] cachedGraphGridLines;
    private float[] cachedGraphTickLines;
    private float[] cachedGraphAxisLines;

    public ProceduralPatternRenderer() {
        linePaint.setStyle(Paint.Style.STROKE);
        dotPaint.setStyle(Paint.Style.FILL);
        axisPaint.setStyle(Paint.Style.STROKE);
        axisPaint.setStrokeCap(Paint.Cap.ROUND);
        axisPaint.setStrokeJoin(Paint.Join.ROUND);
        tickPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    public static boolean isLightBackground(int color) {
        double r = Color.red(color) / 255.0;
        double g = Color.green(color) / 255.0;
        double b = Color.blue(color) / 255.0;
        return (0.2126 * r + 0.7152 * g + 0.0722 * b) > 0.45;
    }

    /**
     * Pre-blends a subtle overlay color onto opaque bgColor so the GPU writes opaque pixels
     * directly with zero framebuffer alpha-blending read-modify-write bandwidth cost.
     */
    private static int blendOpaque(int bgColor, int fgRgb, float alpha) {
        float inv = 1.0f - alpha;
        int r = Math.min(255, Math.max(0, Math.round(Color.red(bgColor) * inv + Color.red(fgRgb) * alpha)));
        int g = Math.min(255, Math.max(0, Math.round(Color.green(bgColor) * inv + Color.green(fgRgb) * alpha)));
        int b = Math.min(255, Math.max(0, Math.round(Color.blue(bgColor) * inv + Color.blue(fgRgb) * alpha)));
        return Color.rgb(r, g, b);
    }

    public static int resolveOpaqueGridColor(int bgColor) {
        return isLightBackground(bgColor)
                ? blendOpaque(bgColor, 0xFF000000, 0.12f)
                : blendOpaque(bgColor, 0xFFFFFFFF, 0.11f);
    }

    public static int resolveOpaquePatternColor(int bgColor) {
        return isLightBackground(bgColor)
                ? blendOpaque(bgColor, 0xFF000000, 0.16f)
                : blendOpaque(bgColor, 0xFFFFFFFF, 0.18f);
    }

    public static int resolveOpaqueAxisColor(int bgColor) {
        return isLightBackground(bgColor)
                ? blendOpaque(bgColor, 0xFF111111, 0.42f)
                : blendOpaque(bgColor, 0xFFFFFFFF, 0.46f);
    }

    private float[] ensureBuffer(int requiredFloats) {
        if (scratchFloats.length < requiredFloats) {
            int next = Math.max(requiredFloats, scratchFloats.length * 2);
            scratchFloats = Arrays.copyOf(scratchFloats, next);
        }
        return scratchFloats;
    }

    /**
     * Static full-screen grid for PLAIN + Grid ON (drawn outside ViewportTransform).
     * Never moves, scales, or shrinks when pinching/panning strokes (matches LiteBoard_Final_1).
     */
    public void drawStaticPlainGrid(Canvas canvas, int viewW, int viewH,
                                    float baseScaleX, float baseScaleY, int bgColor) {
        if (canvas == null || viewW <= 0 || viewH <= 0) return;
        if (viewW != cachedPlainW || viewH != cachedPlainH || cachedPlainGridLines == null) {
            cachedPlainW = viewW;
            cachedPlainH = viewH;
            float stepX = Math.max(24f, GRID_STEP_VIRTUAL * baseScaleX);
            float stepY = Math.max(24f, GRID_STEP_VIRTUAL * baseScaleY);
            int cols = Math.max(0, (int) Math.floor((viewW - 1f) / stepX));
            int rows = Math.max(0, (int) Math.floor((viewH - 1f) / stepY));
            float[] buf = new float[(cols + rows) * 4];
            int idx = 0;
            for (int c = 1; c <= cols; c++) {
                float x = c * stepX;
                buf[idx++] = x; buf[idx++] = 0f;
                buf[idx++] = x; buf[idx++] = viewH;
            }
            for (int r = 1; r <= rows; r++) {
                float y = r * stepY;
                buf[idx++] = 0f;    buf[idx++] = y;
                buf[idx++] = viewW; buf[idx++] = y;
            }
            cachedPlainGridLines = buf;
        }

        if (cachedPlainGridLines.length > 0) {
            linePaint.setColor(resolveOpaqueGridColor(bgColor));
            linePaint.setStrokeWidth(1.5f);
            canvas.drawLines(cachedPlainGridLines, linePaint);
        }
    }

    /**
     * Draws world-space patterns (RULED and DOT_GRID) inside an already-transformed Canvas
     * so they scale and pan smoothly with ink. PLAIN grid and GRAPH are drawn in screen space.
     */
    public void drawWorldSpacePattern(Canvas canvas, CanvasStyleState style, ViewportTransform vt,
                                      int viewW, int viewH) {
        if (canvas == null || style == null || vt == null) return;
        CanvasPattern pat = style.pattern;
        if (pat != CanvasPattern.RULED && pat != CanvasPattern.DOT_GRID) return;

        float visMinX = vt.screenToVirtualX(0f) - 120f;
        float visMinY = vt.screenToVirtualY(0f) - 120f;
        float visMaxX = vt.screenToVirtualX(viewW) + 120f;
        float visMaxY = vt.screenToVirtualY(viewH) + 120f;

        float avgScale = Math.max(0.15f, (vt.getEffectiveScaleX() + vt.getEffectiveScaleY()) * 0.5f);
        int patColor = resolveOpaquePatternColor(style.backgroundColor);

        if (pat == CanvasPattern.RULED) {
            drawWorldRuled(canvas, visMinX, visMinY, visMaxX, visMaxY, avgScale, patColor);
        } else {
            drawWorldDotGrid(canvas, visMinX, visMinY, visMaxX, visMaxY, patColor);
        }
    }

    /**
     * Static, non-pannable 4-quadrant Cartesian Graph in untransformed screen space
     * centered at (W/2, H/2) with double-headed arrows (<----->) at all 4 ends & unlabeled ticks.
     */
    public void drawStaticViewportGraph(Canvas canvas, int viewW, int viewH, float density, int bgColor) {
        if (canvas == null || viewW <= 0 || viewH <= 0) return;
        float d = Math.max(1f, density);
        if (viewW != cachedGraphW || viewH != cachedGraphH || Math.abs(d - cachedGraphDensity) > 0.01f
                || cachedGraphAxisLines == null) {
            rebuildStaticGraphBuffers(viewW, viewH, d);
        }

        int gridColor = resolveOpaquePatternColor(bgColor);
        int axisColor = resolveOpaqueAxisColor(bgColor);

        if (cachedGraphGridLines != null && cachedGraphGridLines.length > 0) {
            linePaint.setColor(gridColor);
            linePaint.setStrokeWidth(Math.max(1f, 1.1f * d));
            canvas.drawLines(cachedGraphGridLines, linePaint);
        }
        if (cachedGraphTickLines != null && cachedGraphTickLines.length > 0) {
            tickPaint.setColor(axisColor);
            tickPaint.setStrokeWidth(Math.max(1.5f, 1.6f * d));
            canvas.drawLines(cachedGraphTickLines, tickPaint);
        }
        if (cachedGraphAxisLines != null && cachedGraphAxisLines.length > 0) {
            axisPaint.setColor(axisColor);
            axisPaint.setStrokeWidth(Math.max(2f, 2.4f * d));
            canvas.drawLines(cachedGraphAxisLines, axisPaint);
        }
    }

    private void rebuildStaticGraphBuffers(int viewW, int viewH, float d) {
        cachedGraphW = viewW;
        cachedGraphH = viewH;
        cachedGraphDensity = d;

        float step = Math.max(24f, 32f * d);
        float cx = viewW * 0.5f;
        float cy = viewH * 0.5f;

        int halfCols = Math.max(1, (int) Math.floor((cx - step * 0.5f) / step));
        int halfRows = Math.max(1, (int) Math.floor((cy - step * 0.5f) / step));

        float[] grid = new float[((halfCols * 2) + (halfRows * 2)) * 4];
        int gIdx = 0;
        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            grid[gIdx++] = x; grid[gIdx++] = 0f;
            grid[gIdx++] = x; grid[gIdx++] = viewH;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            grid[gIdx++] = 0f;    grid[gIdx++] = y;
            grid[gIdx++] = viewW; grid[gIdx++] = y;
        }
        cachedGraphGridLines = grid;

        float tickHalf = Math.max(4f, 5.5f * d);
        float[] ticks = new float[((halfCols * 2) + (halfRows * 2)) * 4];
        int tIdx = 0;
        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            ticks[tIdx++] = x; ticks[tIdx++] = cy - tickHalf;
            ticks[tIdx++] = x; ticks[tIdx++] = cy + tickHalf;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            ticks[tIdx++] = cx - tickHalf; ticks[tIdx++] = y;
            ticks[tIdx++] = cx + tickHalf; ticks[tIdx++] = y;
        }
        cachedGraphTickLines = ticks;

        float margin = Math.max(12f, 16f * d);
        float arrowLen = Math.max(10f, 13f * d);
        float arrowSpread = Math.max(6f, 8f * d);

        float xLeft = margin;
        float xRight = viewW - margin;
        float yTop = margin;
        float yBottom = viewH - margin;

        float[] axes = new float[40];
        int aIdx = 0;
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xRight; axes[aIdx++] = cy;
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xLeft + arrowLen;  axes[aIdx++] = cy - arrowSpread;
        axes[aIdx++] = xLeft;  axes[aIdx++] = cy; axes[aIdx++] = xLeft + arrowLen;  axes[aIdx++] = cy + arrowSpread;
        axes[aIdx++] = xRight; axes[aIdx++] = cy; axes[aIdx++] = xRight - arrowLen; axes[aIdx++] = cy - arrowSpread;
        axes[aIdx++] = xRight; axes[aIdx++] = cy; axes[aIdx++] = xRight - arrowLen; axes[aIdx++] = cy + arrowSpread;
        axes[aIdx++] = cx; axes[aIdx++] = yTop;    axes[aIdx++] = cx; axes[aIdx++] = yBottom;
        axes[aIdx++] = cx; axes[aIdx++] = yTop;    axes[aIdx++] = cx - arrowSpread; axes[aIdx++] = yTop + arrowLen;
        axes[aIdx++] = cx; axes[aIdx++] = yTop;    axes[aIdx++] = cx + arrowSpread; axes[aIdx++] = yTop + arrowLen;
        axes[aIdx++] = cx; axes[aIdx++] = yBottom; axes[aIdx++] = cx - arrowSpread; axes[aIdx++] = yBottom - arrowLen;
        axes[aIdx++] = cx; axes[aIdx++] = yBottom; axes[aIdx++] = cx + arrowSpread; axes[aIdx++] = yBottom - arrowLen;
        cachedGraphAxisLines = axes;
    }

    public void drawForPdf(Canvas canvas, float virtualW, float virtualH, CanvasStyleState style) {
        if (canvas == null || style == null) return;
        CanvasPattern pat = style.pattern;
        int patColor = resolveOpaquePatternColor(style.backgroundColor);

        if (pat == CanvasPattern.GRAPH) {
            drawStaticViewportGraph(canvas, (int) virtualW, (int) virtualH, 1.75f, style.backgroundColor);
        } else if (pat == CanvasPattern.RULED) {
            drawWorldRuled(canvas, 0f, 0f, virtualW, virtualH, 1.0f, patColor);
        } else if (pat == CanvasPattern.DOT_GRID) {
            drawWorldDotGrid(canvas, 0f, 0f, virtualW, virtualH, patColor);
        } else if (style.gridEnabled) {
            drawStaticPlainGrid(canvas, (int) virtualW, (int) virtualH, 1.0f, 1.0f, style.backgroundColor);
        }
    }

    private void drawWorldRuled(Canvas canvas, float minX, float minY, float maxX, float maxY,
                                float avgScale, int color) {
        float step = RULED_STEP_VIRTUAL;
        int startRow = (int) Math.floor(minY / step);
        int endRow = (int) Math.ceil(maxY / step);
        int rows = Math.max(0, endRow - startRow + 1);
        if (rows > 300) {
            step *= 2f;
            startRow = (int) Math.floor(minY / step);
            endRow = (int) Math.ceil(maxY / step);
            rows = Math.max(0, endRow - startRow + 1);
        }

        float[] buf = ensureBuffer(rows * 4);
        int idx = 0;
        for (int r = startRow; r <= endRow; r++) {
            float y = r * step;
            buf[idx++] = minX; buf[idx++] = y;
            buf[idx++] = maxX; buf[idx++] = y;
        }
        if (idx > 0) {
            linePaint.setColor(color);
            linePaint.setStrokeWidth(1.8f / avgScale);
            canvas.drawLines(buf, 0, idx, linePaint);
        }
    }

    private void drawWorldDotGrid(Canvas canvas, float minX, float minY, float maxX, float maxY,
                                  int color) {
        float step = DOT_STEP_VIRTUAL;
        int startCol = (int) Math.floor(minX / step);
        int endCol = (int) Math.ceil(maxX / step);
        int startRow = (int) Math.floor(minY / step);
        int endRow = (int) Math.ceil(maxY / step);

        int cols = Math.max(0, endCol - startCol + 1);
        int rows = Math.max(0, endRow - startRow + 1);
        if (cols * rows > 14000) {
            step *= 2f;
            startCol = (int) Math.floor(minX / step);
            endCol = (int) Math.ceil(maxX / step);
            startRow = (int) Math.floor(minY / step);
            endRow = (int) Math.ceil(maxY / step);
            cols = Math.max(0, endCol - startCol + 1);
            rows = Math.max(0, endRow - startRow + 1);
        }

        float[] buf = ensureBuffer(cols * rows * 2);
        int idx = 0;
        for (int r = startRow; r <= endRow; r++) {
            float y = r * step;
            for (int c = startCol; c <= endCol; c++) {
                buf[idx++] = c * step;
                buf[idx++] = y;
            }
        }
        if (idx > 0) {
            dotPaint.setColor(color);
            dotPaint.setStrokeWidth(DOT_RADIUS_VIRTUAL * 2f);
            canvas.drawPoints(buf, 0, idx, dotPaint);
        }
    }
}
