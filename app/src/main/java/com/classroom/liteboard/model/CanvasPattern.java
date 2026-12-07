package com.classroom.liteboard.model;

/**
 * Per-slide background template mode (zero Bitmap / BitmapShader allocations):
 * - PLAIN: solid background + optional STATIC screen-space grid (only ink zooms/pans).
 * - RULED: horizontal lines in world space (scales & pans smoothly with ink).
 * - DOT_GRID: uniform dots in world space (scales & pans smoothly with ink).
 * - GRAPH: one-time static, non-pannable 4-quadrant Cartesian graph centered at (W/2, H/2)
 *   with double-headed arrows (<----->) at all 4 ends and unlabeled tick marks.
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
