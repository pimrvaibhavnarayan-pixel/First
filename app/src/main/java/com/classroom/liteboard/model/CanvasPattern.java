package com.classroom.liteboard.model;

/**
 * Lightweight per-slide background pattern mode (zero Bitmap / BitmapShader allocations).
 * - PLAIN: standard solid background (with existing grid toggle behavior).
 * - RULED: horizontal lines spaced at ~40dp across the canvas.
 * - GRAPH: static, non-pannable 4-quadrant Cartesian graph centered at (W/2, H/2)
 *   with X/Y axes, double-headed arrows (<----->) at all 4 ends, uniform square grid
 *   radiating from center, and unlabeled perpendicular tick marks (no numbers/text).
 * - DOT_GRID: evenly spaced dots (~32dp interval, ~2dp radius) rendered via drawPoints().
 */
public enum CanvasPattern {
    PLAIN(0),
    RULED(1),
    GRAPH(2),
    DOT_GRID(3);

    public final int code;

    CanvasPattern(int code) {
        this.code = code;
    }

    public static CanvasPattern fromCode(int code) {
        switch (code) {
            case 1: return RULED;
            case 2: return GRAPH;
            case 3: return DOT_GRID;
            default: return PLAIN;
        }
    }
}
