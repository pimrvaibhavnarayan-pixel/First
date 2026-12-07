package com.classroom.liteboard.ui;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.CanvasStyleState;
import com.classroom.liteboard.model.ViewportTransform;
import java.util.Arrays;

/**
 * Zero-Bitmap, zero-BitmapShader procedural pattern renderer.
 * - World-space patterns (PLAIN+Grid, RULED, DOT_GRID) render inside ViewportTransform across
 *   the visible virtual bounds so they scale and pan smoothly with the teacher's ink.
 * - Static GRAPH renders in untransformed viewport space with center origin (W/2, H/2),
 *   X/Y axes with double-headed arrows (<----->) at all 4 ends, symmetric outward square grid,
 *   and unlabeled perpendicular tick marks (no numbers or text).
 * - Uses reusable instance-owned float[] buffers (doubling capacity on growth) to avoid GC churn.
 */
public final class ProceduralPatternRenderer {
    // Virtual-world spacings calibrated for 1920x1080 virtual canvas
    public static final float GRID_STEP_VIRTUAL = 60.0f;
    public static final float RULED_STEP_VIRTUAL = 68.0f;
    public static final float DOT_STEP_VIRTUAL = 54.0f;
    public static final float DOT_RADIUS_VIRTUAL = 3.2f;

    private final Paint linePaint = new Paint();
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float[] scratchFloats = new float[2048];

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

    public static int resolvePatternColor(int bgColor) {
        return isLightBackground(bgColor) ? 0x26000000 : 0x2EFFFFFF;
    }

    public static int resolveAxisColor(int bgColor) {
        return isLightBackground(bgColor) ? 0x66111111 : 0x73FFFFFF;
    }

    private float[] ensureBuffer(int requiredFloats) {
        if (scratchFloats.length < requiredFloats) {
            int next = Math.max(requiredFloats, scratchFloats.length * 2);
            scratchFloats = Arrays.copyOf(scratchFloats, next);
        }
        return scratchFloats;
    }

    /**
     * Draws world-space patterns (Grid, Ruled, Dot-Grid) inside an already-transformed Canvas
     * so they pan and pinch-zoom smoothly with the ink across any visible viewport rectangle.
     */
    public void drawWorldSpacePattern(Canvas canvas, CanvasStyleState style, ViewportTransform vt,
                                      int viewW, int viewH) {
        if (canvas == null || style == null || vt == null) return;
        CanvasPattern pat = style.pattern;
        if (pat == CanvasPattern.GRAPH) return; // Graph is rendered statically in screen space

        float visMinX = vt.screenToVirtualX(0f) - 120f;
        float visMinY = vt.screenToVirtualY(0f) - 120f;
        float visMaxX = vt.screenToVirtualX(viewW) + 120f;
        float visMaxY = vt.screenToVirtualY(viewH) + 120f;

        float avgScale = Math.max(0.15f, (vt.getEffectiveScaleX() + vt.getEffectiveScaleY()) * 0.5f);
        int patColor = resolvePatternColor(style.backgroundColor);

        if (pat == CanvasPattern.RULED) {
            drawWorldRuled(canvas, visMinX, visMinY, visMaxX, visMaxY, avgScale, patColor);
        } else if (pat == CanvasPattern.DOT_GRID) {
            drawWorldDotGrid(canvas, visMinX, visMinY, visMaxX, visMaxY, patColor);
        } else if (style.gridEnabled) {
            drawWorldSquareGrid(canvas, visMinX, visMinY, visMaxX, visMaxY, avgScale, patColor);
        }
    }

    /**
     * Draws static, non-pannable 4-quadrant Cartesian Graph in untransformed screen space
     * centered at (viewW/2, viewH/2) with double-headed arrows (<----->) at all 4 ends
     * and unlabeled perpendicular tick marks.
     */
    public void drawStaticViewportGraph(Canvas canvas, int viewW, int viewH, float density, int bgColor) {
        if (canvas == null || viewW <= 0 || viewH <= 0) return;
        float d = Math.max(1f, density);
        float step = Math.max(24f, 32f * d);
        float cx = viewW * 0.5f;
        float cy = viewH * 0.5f;

        int halfCols = Math.max(1, (int) Math.floor((cx - step * 0.5f) / step));
        int halfRows = Math.max(1, (int) Math.floor((cy - step * 0.5f) / step));

        int gridColor = resolvePatternColor(bgColor);
        int axisColor = resolveAxisColor(bgColor);

        // 1. Symmetric outward square grid lines
        int gridLines = (halfCols * 2) + (halfRows * 2);
        float[] buf = ensureBuffer(gridLines * 4);
        int idx = 0;
        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            buf[idx++] = x; buf[idx++] = 0f;
            buf[idx++] = x; buf[idx++] = viewH;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            buf[idx++] = 0f;    buf[idx++] = y;
            buf[idx++] = viewW; buf[idx++] = y;
        }
        if (idx > 0) {
            linePaint.setColor(gridColor);
            linePaint.setStrokeWidth(Math.max(1f, 1.1f * d));
            canvas.drawLines(buf, 0, idx, linePaint);
        }

        // 2. Unlabeled perpendicular tick marks along X and Y axes
        float tickHalf = Math.max(4f, 5.5f * d);
        int tickCount = (halfCols * 2) + (halfRows * 2);
        buf = ensureBuffer(tickCount * 4);
        idx = 0;
        for (int k = -halfCols; k <= halfCols; k++) {
            if (k == 0) continue;
            float x = cx + k * step;
            buf[idx++] = x; buf[idx++] = cy - tickHalf;
            buf[idx++] = x; buf[idx++] = cy + tickHalf;
        }
        for (int k = -halfRows; k <= halfRows; k++) {
            if (k == 0) continue;
            float y = cy + k * step;
            buf[idx++] = cx - tickHalf; buf[idx++] = y;
            buf[idx++] = cx + tickHalf; buf[idx++] = y;
        }
        if (idx > 0) {
            tickPaint.setColor(axisColor);
            tickPaint.setStrokeWidth(Math.max(1.5f, 1.6f * d));
            canvas.drawLines(buf, 0, idx, tickPaint);
        }

        // 3. Intersecting X and Y axes with double-headed arrows (<----->) at all 4 ends
        float margin = Math.max(12f, 16f * d);
        float arrowLen = Math.max(10f, 13f * d);
        float arrowSpread = Math.max(6f, 8f * d);

        float xLeft = margin;
        float xRight = viewW - margin;
        float yTop = margin;
        float yBottom = viewH - margin;

        buf = ensureBuffer(40);
        idx = 0;
        // X-axis
        buf[idx++] = xLeft;  buf[idx++] = cy; buf[idx++] = xRight; buf[idx++] = cy;
        buf[idx++] = xLeft;  buf[idx++] = cy; buf[idx++] = xLeft + arrowLen;  buf[idx++] = cy - arrowSpread;
        buf[idx++] = xLeft;  buf[idx++] = cy; buf[idx++] = xLeft + arrowLen;  buf[idx++] = cy + arrowSpread;
        buf[idx++] = xRight; buf[idx++] = cy; buf[idx++] = xRight - arrowLen; buf[idx++] = cy - arrowSpread;
        buf[idx++] = xRight; buf[idx++] = cy; buf[idx++] = xRight - arrowLen; buf[idx++] = cy + arrowSpread;
        // Y-axis
        buf[idx++] = cx; buf[idx++] = yTop;    buf[idx++] = cx; buf[idx++] = yBottom;
        buf[idx++] = cx; buf[idx++] = yTop;    buf[idx++] = cx - arrowSpread; buf[idx++] = yTop + arrowLen;
        buf[idx++] = cx; buf[idx++] = yTop;    buf[idx++] = cx + arrowSpread; buf[idx++] = yTop + arrowLen;
        buf[idx++] = cx; buf[idx++] = yBottom; buf[idx++] = cx - arrowSpread; buf[idx++] = yBottom - arrowLen;
        buf[idx++] = cx; buf[idx++] = yBottom; buf[idx++] = cx + arrowSpread; buf[idx++] = yBottom - arrowLen;

        axisPaint.setColor(axisColor);
        axisPaint.setStrokeWidth(Math.max(2f, 2.4f * d));
        canvas.drawLines(buf, 0, idx, axisPaint);
    }

    /**
     * Renders a slide's pattern inside PdfExporter (1920x1080 virtual canvas).
     */
    public void drawForPdf(Canvas canvas, float virtualW, float virtualH, CanvasStyleState style) {
        if (canvas == null || style == null) return;
        CanvasPattern pat = style.pattern;
        int patColor = resolvePatternColor(style.backgroundColor);

        if (pat == CanvasPattern.GRAPH) {
            drawStaticViewportGraph(canvas, (int) virtualW, (int) virtualH, 1.75f, style.backgroundColor);
        } else if (pat == CanvasPattern.RULED) {
            drawWorldRuled(canvas, 0f, 0f, virtualW, virtualH, 1.0f, patColor);
        } else if (pat == CanvasPattern.DOT_GRID) {
            drawWorldDotGrid(canvas, 0f, 0f, virtualW, virtualH, patColor);
        } else if (style.gridEnabled) {
            drawWorldSquareGrid(canvas, 0f, 0f, virtualW, virtualH, 1.0f, patColor);
        }
    }

    private void drawWorldSquareGrid(Canvas canvas, float minX, float minY, float maxX, float maxY,
                                     float avgScale, int color) {
        float step = GRID_STEP_VIRTUAL;
        int startCol = (int) Math.floor(minX / step);
        int endCol = (int) Math.ceil(maxX / step);
        int startRow = (int) Math.floor(minY / step);
        int endRow = (int) Math.ceil(maxY / step);

        int cols = Math.max(0, endCol - startCol + 1);
        int rows = Math.max(0, endRow - startRow + 1);
        if (cols + rows > 450) {
            step *= 2f;
            startCol = (int) Math.floor(minX / step);
            endCol = (int) Math.ceil(maxX / step);
            startRow = (int) Math.floor(minY / step);
            endRow = (int) Math.ceil(maxY / step);
            cols = Math.max(0, endCol - startCol + 1);
            rows = Math.max(0, endRow - startRow + 1);
        }

        float[] buf = ensureBuffer((cols + rows) * 4);
        int idx = 0;
        for (int c = startCol; c <= endCol; c++) {
            float x = c * step;
            buf[idx++] = x; buf[idx++] = minY;
            buf[idx++] = x; buf[idx++] = maxY;
        }
        for (int r = startRow; r <= endRow; r++) {
            float y = r * step;
            buf[idx++] = minX; buf[idx++] = y;
            buf[idx++] = maxX; buf[idx++] = y;
        }
        if (idx > 0) {
            linePaint.setColor(color);
            linePaint.setStrokeWidth(1.5f / avgScale);
            canvas.drawLines(buf, 0, idx, linePaint);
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
        if (cols * rows > 16000) {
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
