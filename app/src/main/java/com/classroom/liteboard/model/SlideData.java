package com.classroom.liteboard.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight vector representation of a single whiteboard slide.
 * Tracks subject folder ownership, native timestamped filename, finalized state,
 * total strokes (>15 rule), and 7-stroke chunk counter (reset to 1 on Undo).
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

    // Subject folder name (e.g., "Subject 1".."Subject 7", custom period folder, or "OtherTeacherJunk")
    public String periodFolder;
    // Saved filename inside periodFolder (e.g., "20261206_101522_123_s_0001.slb")
    public String savedFileName;
    // Once finalized (via '+', navigating away, or loaded from disk), edits overwrite same file/timestamp
    public boolean isFinalized;
    // Total user strokes on this slide (used for >15 strokes 4.5-min periodic save rule)
    public int userStrokeCounter;
    // Active 7-stroke chunk progress (0..7; Undo resets to 0 so next stroke starts at 1 of 7)
    public int chunkStrokeCounter;

    public final List<Stroke> strokes;

    public SlideData(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                     String periodFolder, long nowMs) {
        this.slideId = slideId;
        this.pageNumber = pageNumber;
        this.backgroundColor = backgroundColor;
        this.gridEnabled = gridEnabled;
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
        SlideData copy = new SlideData(slideId, pageNumber, backgroundColor, gridEnabled, periodFolder, createdAtMs);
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
