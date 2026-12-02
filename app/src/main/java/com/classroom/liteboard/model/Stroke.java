package com.classroom.liteboard.model;

import android.graphics.Path;
import java.util.Arrays;

/**
 * Compact primitive-array vector stroke.
 * - Uses primitive float[] arrays (no PointF object churn) for ultra-low RAM and GC pause safety.
 * - Enforces MAX_POINTS_PER_STROKE so continuous long drags can never trigger OOM.
 * - Coordinates live in a fixed 1920x1080 virtual canvas space.
 */
public final class Stroke {
    public static final int TYPE_THIN_PEN = 0;
    public static final int TYPE_THICK_PEN = 1;
    public static final int TYPE_AREA_ERASER = 2;

    public static final int MAX_POINTS_PER_STROKE = 4096;

    public final int color;
    public final float width;
    public final int type;

    public float[] xs;
    public float[] ys;
    public int count;

    public float minX = Float.MAX_VALUE;
    public float minY = Float.MAX_VALUE;
    public float maxX = -Float.MAX_VALUE;
    public float maxY = -Float.MAX_VALUE;

    public Stroke(int color, float width, int type, int initialCapacity) {
        this.color = color;
        this.width = width;
        this.type = type;
        int cap = Math.max(8, Math.min(initialCapacity, MAX_POINTS_PER_STROKE));
        this.xs = new float[cap];
        this.ys = new float[cap];
        this.count = 0;
    }

    public boolean isAtCapacity() {
        return count >= MAX_POINTS_PER_STROKE;
    }

    public boolean addPoint(float x, float y) {
        if (count >= MAX_POINTS_PER_STROKE) {
            return false;
        }
        if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x) || Float.isInfinite(y)) {
            return false;
        }
        if (count > 0) {
            float dx = x - xs[count - 1];
            float dy = y - ys[count - 1];
            // Filter sub-2px IR touch frame micro-jitter
            if (dx * dx + dy * dy < 4.0f) {
                return false;
            }
        }
        ensureCapacity();
        xs[count] = x;
        ys[count] = y;
        count++;
        updateBounds(x, y);
        return true;
    }

    public void forceAddPoint(float x, float y) {
        if (count >= MAX_POINTS_PER_STROKE) return;
        if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x) || Float.isInfinite(y)) return;
        ensureCapacity();
        xs[count] = x;
        ys[count] = y;
        count++;
        updateBounds(x, y);
    }

    private void ensureCapacity() {
        if (count == xs.length) {
            int nextCap = Math.min(MAX_POINTS_PER_STROKE, xs.length * 2);
            xs = Arrays.copyOf(xs, nextCap);
            ys = Arrays.copyOf(ys, nextCap);
        }
    }

    private void updateBounds(float x, float y) {
        if (x < minX) minX = x;
        if (y < minY) minY = y;
        if (x > maxX) maxX = x;
        if (y > maxY) maxY = y;
    }

    public Stroke copyTrimmed() {
        int n = Math.min(count, xs.length);
        Stroke copy = new Stroke(color, width, type, Math.max(1, n));
        if (n > 0) {
            System.arraycopy(xs, 0, copy.xs, 0, n);
            System.arraycopy(ys, 0, copy.ys, 0, n);
            copy.count = n;
            copy.minX = minX;
            copy.minY = minY;
            copy.maxX = maxX;
            copy.maxY = maxY;
        }
        return copy;
    }

    public boolean hitTest(float px, float py, float radius) {
        if (count == 0) return false;
        float pad = radius + width * 0.5f;
        if (px < minX - pad || px > maxX + pad || py < minY - pad || py > maxY + pad) {
            return false;
        }
        float padSq = pad * pad;
        if (count == 1) {
            float dx = px - xs[0];
            float dy = py - ys[0];
            return dx * dx + dy * dy <= padSq;
        }
        for (int i = 1; i < count; i++) {
            if (distToSegmentSq(px, py, xs[i - 1], ys[i - 1], xs[i], ys[i]) <= padSq) {
                return true;
            }
        }
        return false;
    }

    public void buildPath(Path outPath) {
        outPath.reset();
        if (count == 0) return;
        outPath.moveTo(xs[0], ys[0]);
        if (count == 1) {
            outPath.lineTo(xs[0] + 0.1f, ys[0] + 0.1f);
            return;
        }
        for (int i = 1; i < count - 1; i++) {
            float midX = (xs[i] + xs[i + 1]) * 0.5f;
            float midY = (ys[i] + ys[i + 1]) * 0.5f;
            outPath.quadTo(xs[i], ys[i], midX, midY);
        }
        outPath.lineTo(xs[count - 1], ys[count - 1]);
    }

    private static float distToSegmentSq(float px, float py, float x1, float y1, float x2, float y2) {
        float vx = x2 - x1;
        float vy = y2 - y1;
        float wx = px - x1;
        float wy = py - y1;
        float c1 = vx * wx + vy * wy;
        if (c1 <= 0f) return wx * wx + wy * wy;
        float c2 = vx * vx + vy * vy;
        if (c2 <= c1) {
            float dx = px - x2;
            float dy = py - y2;
            return dx * dx + dy * dy;
        }
        float t = c1 / c2;
        float projX = x1 + t * vx;
        float projY = y1 + t * vy;
        float dx = px - projX;
        float dy = py - projY;
        return dx * dx + dy * dy;
    }
}
