package com.classroom.liteboard.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Vector model of a single whiteboard slide, holding decoupled CanvasStyleState
 * and chronological vector strokes.
 */
public final class SlideData {
    public static final int DEFAULT_BG_COLOR = 0xFF333E3E;
    public static final int MAX_STROKES_PER_SLIDE = 3000;

    public final String slideId;
    public int pageNumber;
    public CanvasStyleState style;
    public long createdAtMs;
    public long updatedAtMs;
    public long exportedAtMs;

    public String periodFolder;
    public String savedFileName;
    public boolean isFinalized;
    public int userStrokeCounter;
    public int chunkStrokeCounter;

    public final List<Stroke> strokes;

    public SlideData(String slideId, int pageNumber, CanvasStyleState style,
                     String periodFolder, long nowMs) {
        this.slideId = slideId;
        this.pageNumber = pageNumber;
        this.style = style != null ? style : new CanvasStyleState(DEFAULT_BG_COLOR, true, CanvasPattern.PLAIN);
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
        return style != null && style.isStaticLockedGraph();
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
        SlideData copy = new SlideData(slideId, pageNumber, style.copy(), periodFolder, createdAtMs);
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
