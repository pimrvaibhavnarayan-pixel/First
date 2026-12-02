package com.classroom.liteboard.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight vector representation of a single whiteboard slide.
 */
public final class SlideData {
    public static final int DEFAULT_BG_COLOR = 0xFF333E3E;
    public static final int MAX_STROKES_PER_SLIDE = 3000;

    public final String slideId;
    public int pageNumber;
    public int backgroundColor;
    public boolean gridEnabled;
    public long createdAtMs;
    public long updatedAtMs;
    public long exportedAtMs;
    public final List<Stroke> strokes;

    public SlideData(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled, long nowMs) {
        this.slideId = slideId;
        this.pageNumber = pageNumber;
        this.backgroundColor = backgroundColor;
        this.gridEnabled = gridEnabled;
        this.createdAtMs = nowMs;
        this.updatedAtMs = nowMs;
        this.exportedAtMs = 0L;
        this.strokes = new ArrayList<>();
    }

    public boolean hasVisibleInk() {
        for (int i = 0; i < strokes.size(); i++) {
            Stroke s = strokes.get(i);
            if (s != null && s.type != Stroke.TYPE_AREA_ERASER && s.count > 0) {
                return true;
            }
        }
        return false;
    }

    public SlideData snapshotForIo() {
        SlideData copy = new SlideData(slideId, pageNumber, backgroundColor, gridEnabled, createdAtMs);
        copy.updatedAtMs = updatedAtMs;
        copy.exportedAtMs = exportedAtMs;
        for (int i = 0; i < strokes.size(); i++) {
            Stroke st = strokes.get(i);
            if (st != null && st.count > 0) {
                copy.strokes.add(st.copyTrimmed());
            }
        }
        return copy;
    }
}
