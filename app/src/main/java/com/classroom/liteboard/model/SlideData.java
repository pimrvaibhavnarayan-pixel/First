package com.classroom.liteboard.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight vector representation of a single whiteboard slide.
 * Tracks period folder ownership, native timestamped filename, and whether this slide
 * is finalized (so editing an earlier slide overwrites its original filename in-place).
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

    // Period folder name (e.g., "Period1".."Period5", "OtherTeacherJunk")
    public String periodFolder;
    // Current saved filename in periodFolder (e.g., "20261206_101522_123_s_0001.slb")
    public String savedFileName;
    // Once finalized (via '+', manual save, or loaded from disk), edits keep savedFileName unchanged
    public boolean isFinalized;
    // Count of user strokes added on this slide (used for >15 stroke periodic-save trigger)
    public int userStrokeCounter;

    public final List<Stroke> strokes;

    public SlideData(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                     String periodFolder, long nowMs) {
        this.slideId = slideId;
        this.pageNumber = pageNumber;
        this.backgroundColor = backgroundColor;
        this.gridEnabled = gridEnabled;
        this.periodFolder = periodFolder != null ? periodFolder : "OtherTeacherJunk";
        this.createdAtMs = nowMs;
        this.updatedAtMs = nowMs;
        this.exportedAtMs = 0L;
        this.savedFileName = "";
        this.isFinalized = false;
        this.userStrokeCounter = 0;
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

    public SlideData snapshotForIo() {
        SlideData copy = new SlideData(slideId, pageNumber, backgroundColor, gridEnabled, periodFolder, createdAtMs);
        copy.updatedAtMs = updatedAtMs;
        copy.exportedAtMs = exportedAtMs;
        copy.savedFileName = savedFileName;
        copy.isFinalized = isFinalized;
        copy.userStrokeCounter = userStrokeCounter;
        for (int i = 0; i < strokes.size(); i++) {
            Stroke st = strokes.get(i);
            if (st != null && st.count > 0) {
                copy.strokes.add(st.copyTrimmed());
            }
        }
        return copy;
    }
}
