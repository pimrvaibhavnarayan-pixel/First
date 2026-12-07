package com.classroom.liteboard.model;

/**
 * Encapsulates a slide's visual background style (color + grid toggle + pattern).
 * Completely isolated from ViewportTransform and GestureController so pan/zoom or
 * multi-touch gestures can never alter or reset the active background.
 */
public final class CanvasStyleState {
    public final int backgroundColor;
    public final boolean gridEnabled;
    public final CanvasPattern pattern;

    public CanvasStyleState(int backgroundColor, boolean gridEnabled, CanvasPattern pattern) {
        this.backgroundColor = backgroundColor;
        this.gridEnabled = gridEnabled;
        this.pattern = pattern != null ? pattern : CanvasPattern.PLAIN;
    }

    public boolean isStaticLockedGraph() {
        return pattern == CanvasPattern.GRAPH;
    }

    public CanvasStyleState withBackgroundColor(int newColor) {
        return new CanvasStyleState(newColor, gridEnabled, pattern);
    }

    public CanvasStyleState withGridEnabled(boolean newGrid) {
        return new CanvasStyleState(backgroundColor, newGrid, pattern);
    }

    public CanvasStyleState withPattern(CanvasPattern newPattern) {
        return new CanvasStyleState(backgroundColor, gridEnabled, newPattern);
    }

    public CanvasStyleState copy() {
        return new CanvasStyleState(backgroundColor, gridEnabled, pattern);
    }
}
