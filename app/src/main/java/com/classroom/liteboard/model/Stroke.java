package com.classroom.liteboard.model;

import android.graphics.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Compact primitive-array vector stroke in 1920x1080 virtual space.
 * - Lazily caches a Path for smooth 60fps pinch-zoom and panning without per-frame allocations;
 *   cache can be cleared instantly under memory pressure.
 * - Uses fast Liang-Barsky vector segment clipping for ink-only Square Area & Palm erasing
 *   so background color and static grid lines are NEVER erased.
 */
public final class Stroke {
    public static final int TYPE_THIN_PEN = 0;
    public static final int TYPE_THICK_PEN = 1;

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

    private transient Path cachedPath;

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
        if (count >= MAX_POINTS_PER_STROKE) return false;
        if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x) || Float.isInfinite(y)) return false;
        if (count > 0) {
            float dx = x - xs[count - 1];
            float dy = y - ys[count - 1];
            if (dx * dx + dy * dy < 4.0f) {
                return false;
            }
        }
        ensureCapacity();
        xs[count] = x;
        ys[count] = y;
        count++;
        updateBounds(x, y);
        cachedPath = null;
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
        cachedPath = null;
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

    public Path getOrBuildCachedPath() {
        if (cachedPath == null) {
            Path p = new Path();
            buildPath(p);
            cachedPath = p;
        }
        return cachedPath;
    }

    public void clearCachedPath() {
        cachedPath = null;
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

    public boolean intersectsRect(float left, float top, float right, float bottom) {
        if (count == 0) return false;
        float halfW = width * 0.5f;
        return !(maxX + halfW < left || minX - halfW > right || maxY + halfW < top || minY - halfW > bottom);
    }

    public List<Stroke> eraseInsideRect(float left, float top, float right, float bottom) {
        if (!intersectsRect(left, top, right, bottom)) {
            return null;
        }
        if (count == 1) {
            if (pointInRect(xs[0], ys[0], left, top, right, bottom)) {
                return new ArrayList<>(0);
            }
            return null;
        }

        boolean modified = false;
        List<Stroke> pieces = new ArrayList<>(2);
        Stroke activePiece = null;
        float[] tRange = new float[2];

        for (int i = 1; i < count; i++) {
            float x0 = xs[i - 1];
            float y0 = ys[i - 1];
            float x1 = xs[i];
            float y1 = ys[i];

            if (!clipSegmentLiangBarsky(x0, y0, x1, y1, left, top, right, bottom, tRange)) {
                if (activePiece == null) {
                    activePiece = new Stroke(color, width, type, 16);
                    activePiece.forceAddPoint(x0, y0);
                }
                activePiece.forceAddPoint(x1, y1);
            } else {
                modified = true;
                float t0 = tRange[0];
                float t1 = tRange[1];

                if (t0 > 0.001f) {
                    float ix0 = x0 + t0 * (x1 - x0);
                    float iy0 = y0 + t0 * (y1 - y0);
                    if (activePiece == null) {
                        activePiece = new Stroke(color, width, type, 16);
                        activePiece.forceAddPoint(x0, y0);
                    }
                    activePiece.forceAddPoint(ix0, iy0);
                    pieces.add(activePiece.copyTrimmed());
                    activePiece = null;
                } else if (activePiece != null) {
                    pieces.add(activePiece.copyTrimmed());
                    activePiece = null;
                }

                if (t1 < 0.999f) {
                    float ix1 = x0 + t1 * (x1 - x0);
                    float iy1 = y0 + t1 * (y1 - y0);
                    activePiece = new Stroke(color, width, type, 16);
                    activePiece.forceAddPoint(ix1, iy1);
                    activePiece.forceAddPoint(x1, y1);
                }
            }
        }

        if (!modified) {
            return null;
        }
        if (activePiece != null && activePiece.count > 0) {
            pieces.add(activePiece.copyTrimmed());
        }
        return pieces;
    }

    private static boolean pointInRect(float x, float y, float l, float t, float r, float b) {
        return x >= l && x <= r && y >= t && y <= b;
    }

    private static boolean clipSegmentLiangBarsky(float x0, float y0, float x1, float y1,
                                                  float left, float top, float right, float bottom,
                                                  float[] outT) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float t0 = 0f;
        float t1 = 1f;

        float[] p = {-dx, dx, -dy, dy};
        float[] q = {x0 - left, right - x0, y0 - top, bottom - y0};

        for (int i = 0; i < 4; i++) {
            if (p[i] == 0f) {
                if (q[i] < 0f) return false;
            } else {
                float t = q[i] / p[i];
                if (p[i] < 0f) {
                    if (t > t1) return false;
                    if (t > t0) t0 = t;
                } else {
                    if (t < t0) return false;
                    if (t < t1) t1 = t;
                }
            }
        }
        if (t0 > t1) return false;
        outT[0] = t0;
        outT[1] = t1;
        return true;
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
