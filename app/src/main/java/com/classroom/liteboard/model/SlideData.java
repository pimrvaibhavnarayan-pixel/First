package com.classroom.liteboard.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight vector representation of a single whiteboard slide.
 * Stores per-slide backgroundColor, gridEnabled, and pattern (CanvasPattern)
 * so mixed-pattern slides render identically on screen and in exported PDFs.
 */
public final class SlideData {
    public static final int DEFAULT_BG_COLOR = 0xFF333E3E;
    public static final int MAX_STROKES_PER_SLIDE = 3000;

    public final String slideId;
    public int pageNumber;
    public int backgroundColor;
    public boolean gridEnabled;
    public CanvasPattern pattern;
    public long createdAtMs;
    public long updatedAtMs;
    public long exportedAtMs;

    public String periodFolder;
    public String savedFileName;
    public boolean isFinalized;
    public int userStrokeCounter;
    public int chunkStrokeCounter;

    public final List<Stroke> strokes;

    public SlideData(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                     CanvasPattern pattern, String periodFolder, long nowMs) {
        this.slideId = slideId;
        this.pageNumber = pageNumber;
        this.backgroundColor = backgroundColor;
        this.gridEnabled = gridEnabled;
        this.pattern = pattern != null ? pattern : CanvasPattern.PLAIN;
        this.periodFolder = (periodFolder != null && !periodFolder.isEmpty()) ? periodFolder : "OtherTeacherJunk";
        this.createdAtMs = nowMs;
        this.updatedAtMs = nowMs;
        this.exportedAtMs = 0L;
        this.savedFileName = "";
        this.isFinalized = false;
        this.userStrokeCounter = 0;
        this.chunkStrokeCounter = 0;
        this.strokes = new ArrayList<>();
    }

    public boolean isStaticGraph() {
        return pattern == CanvasPattern.GRAPH;
    }

    public boolean hasVisibleInk() {
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            if (s != null && s.count > 0) {
                return true;
            }
        }
        return false;
    }

    public void clearCachedPaths() {
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            if (s != null) s.clearCachedPath();
        }
    }

    public SlideData snapshotForIo() {
        SlideData copy = new SlideData(slideId, pageNumber, backgroundColor, gridEnabled,
                pattern, periodFolder, createdAtMs);
        copy.updatedAtMs = updatedAtMs;
        copy.exportedAtMs = exportedAtMs;
        copy.savedFileName = savedFileName;
        copy.isFinalized = isFinalized;
        copy.userStrokeCounter = userStrokeCounter;
        copy.chunkStrokeCounter = chunkStrokeCounter;
        for (int i = 0; i < strokes.size(); i++) {
            Stroke st = strokes.get(i);
            if (st != null && st.count > 0) {
                copy.strokes.add(st.copyTrimmed());
            }
        }
        return copy;
    }
}
