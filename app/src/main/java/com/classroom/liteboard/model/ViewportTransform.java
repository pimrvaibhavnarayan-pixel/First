package com.classroom.liteboard.model;

import android.graphics.Canvas;
import com.classroom.liteboard.export.PdfExporter;

/**
 * Encapsulates the 2D viewport transform between screen coordinates and 1920x1080 virtual
 * world coordinates. Supports locking at identity (1.0x, 0, 0) for static Graph slides
 * while allowing full pan & pinch-zoom across all tools (pens AND erasers) on other slides.
 */
public final class ViewportTransform {
    public static final float MIN_ZOOM = 0.35f;
    public static final float MAX_ZOOM = 4.0f;

    private float baseScaleX = 1.0f;
    private float baseScaleY = 1.0f;
    private float zoomScale = 1.0f;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private boolean locked = false;

    public void setViewportSize(int viewW, int viewH) {
        if (viewW > 0 && viewH > 0) {
            this.baseScaleX = (float) viewW / PdfExporter.VIRTUAL_W;
            this.baseScaleY = (float) viewH / PdfExporter.VIRTUAL_H;
        }
    }

    public void setLocked(boolean lock) {
        this.locked = lock;
        if (lock) {
            reset();
        }
    }

    public boolean isLocked() {
        return locked;
    }

    public void reset() {
        this.zoomScale = 1.0f;
        this.panX = 0.0f;
        this.panY = 0.0f;
    }

    public float getZoomScale() {
        return zoomScale;
    }

    public float getPanX() {
        return panX;
    }

    public float getPanY() {
        return panY;
    }

    public float getEffectiveScaleX() {
        return baseScaleX * zoomScale;
    }

    public float getEffectiveScaleY() {
        return baseScaleY * zoomScale;
    }

    public float screenToVirtualX(float sx) {
        if (locked) {
            return sx / Math.max(0.001f, baseScaleX);
        }
        return (sx - panX) / Math.max(0.001f, baseScaleX * zoomScale);
    }

    public float screenToVirtualY(float sy) {
        if (locked) {
            return sy / Math.max(0.001f, baseScaleY);
        }
        return (sy - panY) / Math.max(0.001f, baseScaleY * zoomScale);
    }

    public float virtualToScreenX(float vx) {
        if (locked) {
            return vx * baseScaleX;
        }
        return panX + vx * baseScaleX * zoomScale;
    }

    public float virtualToScreenY(float vy) {
        if (locked) {
            return vy * baseScaleY;
        }
        return panY + vy * baseScaleY * zoomScale;
    }

    public void applyToCanvas(Canvas canvas) {
        if (locked) {
            canvas.scale(baseScaleX, baseScaleY);
        } else {
            canvas.translate(panX, panY);
            canvas.scale(baseScaleX * zoomScale, baseScaleY * zoomScale);
        }
    }

    public void panAndZoom(float dx, float dy, float factor, float pivotX, float pivotY,
                           int viewW, int viewH) {
        if (locked) return;
        panX += dx;
        panY += dy;

        if (factor > 0.0f && Math.abs(factor - 1.0f) > 0.0001f) {
            float nextZoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoomScale * factor));
            float applied = nextZoom / zoomScale;
            panX = pivotX - (pivotX - panX) * applied;
            panY = pivotY - (pivotY - panY) * applied;
            zoomScale = nextZoom;
        }
        clampPan(viewW, viewH);
    }

    public void clampPan(int viewW, int viewH) {
        if (locked || viewW <= 0 || viewH <= 0) return;
        float scaledW = viewW * zoomScale;
        float scaledH = viewH * zoomScale;
        float marginX = viewW * 0.75f;
        float marginY = viewH * 0.75f;
        float minPanX = viewW - scaledW - marginX;
        float maxPanX = marginX;
        float minPanY = viewH - scaledH - marginY;
        float maxPanY = marginY;
        if (panX < minPanX) panX = minPanX;
        if (panX > maxPanX) panX = maxPanX;
        if (panY < minPanY) panY = minPanY;
        if (panY > maxPanY) panY = maxPanY;
    }
}
