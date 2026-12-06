package com.classroom.liteboard.schedule;

import android.content.Context;
import com.classroom.liteboard.util.AppPrefs;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Generic Mon-Fri IST Day-Aware Timetable (no AlarmManager alarms).
 *
 * Default timetable loaded directly from generic_timetable final.docx with only contradictory
 * overlap corrected (12:10-1:00 followed by 1:00-1:30 -> next start taken as previous end):
 *   - Subject folders: "Subject 1" through "Subject 7" (plus custom period names & "OtherTeacherJunk").
 *   - NO SAVES break (13:00-13:30) + non-class slots (SPORTS / LIBRARY) skip live folder saving
 *     while allowing background PDF exports & Google Drive uploads to continue normally.
 *   - Exports trigger silently 15 minutes after each savable period ends.
 *   - Any notes written outside scheduled periods / after hours / weekends route to OtherTeacherJunk
 *     and upload to Google Drive on the next Mon-Fri working day as soon as the app runs.
 */
public final class PeriodSchedule {
    public static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");
    public static final long EXPORT_DELAY_MS = 15L * 60_000L; // 15 minutes after period end
    public static final String LABEL_JUNK = "otherTeacherJunk";
    public static final String FOLDER_JUNK = "OtherTeacherJunk";

    public static final String[] DEFAULT_SUBJECT_FOLDERS = {
            "Subject 1", "Subject 2", "Subject 3", "Subject 4",
            "Subject 5", "Subject 6", "Subject 7"
    };

    public static final String[] DAY_NAMES = {"MON", "TUE", "WED", "THU", "FRI"};

    public static final class Slot {
        public final int dayIndex;       // 0=MON .. 4=FRI
        public String name;              // Display / period name (e.g., "Subject 6 LAB", "NO SAVES", custom)
        public String subjectFolder;     // Target folder under Subjects/ (e.g., "Subject 6")
        public int startMin;             // Minutes from midnight (IST)
        public int endMin;               // Minutes from midnight (IST)
        public boolean noSave;           // True for NO SAVES / break slots

        public Slot(int dayIndex, String name, String subjectFolder, int startMin, int endMin, boolean noSave) {
            this.dayIndex = dayIndex;
            this.name = name != null ? name.trim() : "Period";
            this.subjectFolder = sanitizeFolderName(subjectFolder != null && !subjectFolder.trim().isEmpty()
                    ? subjectFolder : this.name);
            this.startMin = startMin;
            this.endMin = endMin;
            this.noSave = noSave;
        }

        public String slotKey(String istDateYmd) {
            return istDateYmd + "_" + DAY_NAMES[Math.max(0, Math.min(4, dayIndex))]
                    + "_" + startMin + "_" + endMin + "_" + sanitizeFileTag(name);
        }

        public String pdfPrefix() {
            return sanitizeFileTag(name);
        }
    }

    public static final class ResolvedSlot {
        public final Slot slot;          // null if outside Mon-Fri timetable (junk/after-hours)
        public final boolean isNoSave;
        public final String folderName;  // Subject folder or OtherTeacherJunk (empty if isNoSave)
        public final String periodName;

        public ResolvedSlot(Slot slot, boolean isNoSave, String folderName, String periodName) {
            this.slot = slot;
            this.isNoSave = isNoSave;
            this.folderName = folderName;
            this.periodName = periodName;
        }
    }

    public static final class DueExportWindow {
        public final String slotKey;
        public final String periodName;
        public final String pdfPrefix;
        public final String subjectFolder;
        public final String istDateYmd;
        public final long windowStartMs;
        public final long windowEndMs;
        public final long exportReadyAtMs;

        public DueExportWindow(String slotKey, String periodName, String pdfPrefix,
                               String subjectFolder, String istDateYmd,
                               long windowStartMs, long windowEndMs, long exportReadyAtMs) {
            this.slotKey = slotKey;
            this.periodName = periodName;
            this.pdfPrefix = pdfPrefix;
            this.subjectFolder = subjectFolder;
            this.istDateYmd = istDateYmd;
            this.windowStartMs = windowStartMs;
            this.windowEndMs = windowEndMs;
            this.exportReadyAtMs = exportReadyAtMs;
        }
    }

    private PeriodSchedule() {}

    // ---------------------------------------------------------
    // Default Timetable (from generic_timetable final.docx)
    // Contradictory 12:10-1:00 / 12:50-1:30 fixed to 12:10-13:00 & 13:00-13:30
    // ---------------------------------------------------------
    public static List<Slot> buildDefaultTimetable() {
        List<Slot> list = new ArrayList<>();
        // MON (dayIndex 0)
        list.add(new Slot(0, "Subject 1",     "Subject 1", 9 * 60 + 30,  10 * 60 + 30, false));
        list.add(new Slot(0, "Subject 2",     "Subject 2", 10 * 60 + 30, 11 * 60 + 20, false));
        list.add(new Slot(0, "Subject 5",     "Subject 5", 11 * 60 + 20, 13 * 60 + 0,  false));
        list.add(new Slot(0, "NO SAVES",      "",          13 * 60 + 0,  13 * 60 + 30, true));
        list.add(new Slot(0, "Subject 3",     "Subject 3", 13 * 60 + 30, 14 * 60 + 30, false));
        list.add(new Slot(0, "Subject 6 LAB", "Subject 6", 14 * 60 + 30, 16 * 60 + 10, false));
        list.add(new Slot(0, "Library",       "",          16 * 60 + 10, 16 * 60 + 40, true));

        // TUE (dayIndex 1)
        list.add(new Slot(1, "Subject 3",     "Subject 3", 9 * 60 + 30,  10 * 60 + 30, false));
        list.add(new Slot(1, "Subject 2",     "Subject 2", 10 * 60 + 30, 11 * 60 + 20, false));
        list.add(new Slot(1, "Subject 1 LAB", "Subject 1", 11 * 60 + 20, 13 * 60 + 0,  false));
        list.add(new Slot(1, "NO SAVES",      "",          13 * 60 + 0,  13 * 60 + 30, true));
        list.add(new Slot(1, "Subject 4 LAB", "Subject 4", 13 * 60 + 30, 15 * 60 + 20, false));
        list.add(new Slot(1, "Sports",        "",          15 * 60 + 20, 16 * 60 + 40, true));

        // WED (dayIndex 2)
        list.add(new Slot(2, "Subject 1",     "Subject 1", 9 * 60 + 30,  10 * 60 + 30, false));
        list.add(new Slot(2, "Subject 2",     "Subject 2", 10 * 60 + 30, 11 * 60 + 20, false));
        list.add(new Slot(2, "Subject 4",     "Subject 4", 11 * 60 + 20, 13 * 60 + 0,  false));
        list.add(new Slot(2, "NO SAVES",      "",          13 * 60 + 0,  13 * 60 + 30, true));
        list.add(new Slot(2, "Subject 5",     "Subject 5", 13 * 60 + 30, 15 * 60 + 20, false));
        list.add(new Slot(2, "Sports",        "",          15 * 60 + 20, 16 * 60 + 40, true));

        // THU (dayIndex 3)
        list.add(new Slot(3, "Subject 1",     "Subject 1", 9 * 60 + 30,  10 * 60 + 30, false));
        list.add(new Slot(3, "Subject 2",     "Subject 2", 10 * 60 + 30, 11 * 60 + 20, false));
        list.add(new Slot(3, "Subject 3",     "Subject 3", 11 * 60 + 20, 12 * 60 + 10, false));
        list.add(new Slot(3, "Subject 4",     "Subject 4", 12 * 60 + 10, 13 * 60 + 0,  false));
        list.add(new Slot(3, "NO SAVES",      "",          13 * 60 + 0,  13 * 60 + 30, true));
        list.add(new Slot(3, "Subject 3 LAB", "Subject 3", 13 * 60 + 30, 15 * 60 + 20, false));
        list.add(new Slot(3, "Sports",        "",          15 * 60 + 20, 16 * 60 + 40, true));

        // FRI (dayIndex 4)
        list.add(new Slot(4, "Subject 1",     "Subject 1", 9 * 60 + 30,  10 * 60 + 30, false));
        list.add(new Slot(4, "Subject 2",     "Subject 2", 10 * 60 + 30, 11 * 60 + 20, false));
        list.add(new Slot(4, "Subject 7 LAB", "Subject 7", 11 * 60 + 20, 12 * 60 + 10, false));
        list.add(new Slot(4, "Subject 4",     "Subject 4", 12 * 60 + 10, 13 * 60 + 0,  false));
        list.add(new Slot(4, "NO SAVES",      "",          13 * 60 + 0,  13 * 60 + 30, true));
        list.add(new Slot(4, "Subject 5",     "Subject 5", 13 * 60 + 30, 15 * 60 + 20, false));
        list.add(new Slot(4, "Sports",        "",          15 * 60 + 20, 16 * 60 + 40, true));

        return resolveAllDayConflicts(list);
    }

    /**
     * Resolves any overlapping/contradictory slot boundaries per weekday:
     * start of next period is taken as end of previous period when endMin > next.startMin.
     */
    public static List<Slot> resolveAllDayConflicts(List<Slot> input) {
        List<Slot> out = new ArrayList<>();
        for (int day = 0; day < 5; day++) {
            List<Slot> daySlots = new ArrayList<>();
            for (int i = 0; i < input.size(); i++) {
                Slot s = input.get(i);
                if (s != null && s.dayIndex == day && s.startMin >= 0 && s.endMin > s.startMin && s.endMin <= 24 * 60) {
                    daySlots.add(s);
                }
            }
            Collections.sort(daySlots, new Comparator<Slot>() {
                @Override
                public int compare(Slot a, Slot b) {
                    int c = Integer.compare(a.startMin, b.startMin);
                    return c != 0 ? c : Integer.compare(a.endMin, b.endMin);
                }
            });
            for (int i = 0; i < daySlots.size() - 1; i++) {
                Slot cur = daySlots.get(i);
                Slot next = daySlots.get(i + 1);
                if (cur.endMin > next.startMin) {
                    if (next.startMin > cur.startMin) {
                        cur.endMin = next.startMin;
                    } else {
                        next.startMin = cur.endMin;
                    }
                }
            }
            for (int i = 0; i < daySlots.size(); i++) {
                Slot s = daySlots.get(i);
                if (s.endMin > s.startMin) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    public static List<Slot> loadTimetable(Context ctx) {
        String blob = AppPrefs.getCustomTimetableBlob(ctx);
        if (blob == null || blob.trim().isEmpty()) {
            return buildDefaultTimetable();
        }
        List<Slot> parsed = deserializeTimetable(blob);
        if (parsed.isEmpty()) {
            return buildDefaultTimetable();
        }
        return resolveAllDayConflicts(parsed);
    }

    public static List<Slot> getSlotsForDay(Context ctx, int dayIndex) {
        List<Slot> all = loadTimetable(ctx);
        List<Slot> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).dayIndex == dayIndex) {
                out.add(all.get(i));
            }
        }
        return out;
    }

    public static void saveTimetable(Context ctx, List<Slot> slots) {
        List<Slot> clean = resolveAllDayConflicts(slots);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clean.size(); i++) {
            Slot s = clean.get(i);
            sb.append(s.dayIndex).append('\t')
              .append(cleanField(s.name)).append('\t')
              .append(cleanField(s.subjectFolder)).append('\t')
              .append(s.startMin).append('\t')
              .append(s.endMin).append('\t')
              .append(s.noSave ? "1" : "0").append('\n');
        }
        AppPrefs.saveCustomTimetableBlob(ctx, sb.toString());
    }

    public static void resetToDefaultTimetable(Context ctx) {
        AppPrefs.clearCustomTimetable(ctx);
    }

    private static List<Slot> deserializeTimetable(String blob) {
        List<Slot> list = new ArrayList<>();
        String[] lines = blob.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] p = line.split("\t", -1);
            if (p.length < 6) continue;
            try {
                int day = Integer.parseInt(p[0]);
                if (day < 0 || day > 4) continue;
                String name = p[1];
                String folder = p[2];
                int startMin = Integer.parseInt(p[3]);
                int endMin = Integer.parseInt(p[4]);
                boolean noSave = "1".equals(p[5]);
                if (startMin >= 0 && endMin > startMin && endMin <= 24 * 60) {
                    list.add(new Slot(day, name, folder, startMin, endMin, noSave));
                }
            } catch (Throwable ignored) {
            }
        }
        return list;
    }

    public static Set<String> getAllKnownSubjectFolders(Context ctx) {
        Set<String> folders = new LinkedHashSet<>();
        for (int i = 0; i < DEFAULT_SUBJECT_FOLDERS.length; i++) {
            folders.add(DEFAULT_SUBJECT_FOLDERS[i]);
        }
        List<Slot> slots = loadTimetable(ctx);
        for (int i = 0; i < slots.size(); i++) {
            Slot s = slots.get(i);
            if (!s.noSave && s.subjectFolder != null && !s.subjectFolder.isEmpty()) {
                folders.add(s.subjectFolder);
            }
        }
        folders.add(FOLDER_JUNK);
        return folders;
    }

    /**
     * Resolves the currently running slot for a given IST timestamp.
     * - Always routes to the CURRENTLY running period (never back into an already-ended period).
     * - Returns isNoSave=true during NO SAVES / Sports / Library slots.
     * - Returns OtherTeacherJunk outside scheduled school hours or on weekends.
     */
    public static ResolvedSlot resolveActiveSlot(Context ctx, long timeMs) {
        Calendar cal = Calendar.getInstance(IST);
        cal.setTimeInMillis(timeMs);
        int dayIdx = calendarDowToDayIndex(cal.get(Calendar.DAY_OF_WEEK));
        if (dayIdx < 0) {
            return new ResolvedSlot(null, false, FOLDER_JUNK, LABEL_JUNK);
        }
        int minOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        List<Slot> daySlots = getSlotsForDay(ctx, dayIdx);

        // Pick active slot where startMin <= minOfDay < endMin
        for (int i = 0; i < daySlots.size(); i++) {
            Slot s = daySlots.get(i);
            if (minOfDay >= s.startMin && minOfDay < s.endMin) {
                if (s.noSave) {
                    return new ResolvedSlot(s, true, "", s.name);
                }
                return new ResolvedSlot(s, false, s.subjectFolder, s.name);
            }
        }
        return new ResolvedSlot(null, false, FOLDER_JUNK, LABEL_JUNK);
    }

    public static boolean isNoSaveNow(Context ctx, long timeMs) {
        return resolveActiveSlot(ctx, timeMs).isNoSave;
    }

    public static boolean isWorkingDayIst(long timeMs) {
        Calendar cal = Calendar.getInstance(IST);
        cal.setTimeInMillis(timeMs);
        return calendarDowToDayIndex(cal.get(Calendar.DAY_OF_WEEK)) >= 0;
    }

    /**
     * Returns all savable periods from the last 7 days (including today) whose
     * periodEnd + 15 minutes has already passed as of nowMs.
     */
    public static List<DueExportWindow> listDuePeriodExportWindows(Context ctx, long nowMs) {
        List<DueExportWindow> due = new ArrayList<>();
        List<Slot> timetable = loadTimetable(ctx);

        Calendar base = Calendar.getInstance(IST);
        base.setTimeInMillis(nowMs);
        base.set(Calendar.HOUR_OF_DAY, 0);
        base.set(Calendar.MINUTE, 0);
        base.set(Calendar.SECOND, 0);
        base.set(Calendar.MILLISECOND, 0);

        // Check up to 7 days back so missed periods upload on the next Mon-Fri working day
        for (int offset = 6; offset >= 0; offset--) {
            Calendar day = (Calendar) base.clone();
            day.add(Calendar.DAY_OF_YEAR, -offset);
            int dayIdx = calendarDowToDayIndex(day.get(Calendar.DAY_OF_WEEK));
            if (dayIdx < 0) continue;

            long midnight = day.getTimeInMillis();
            String ymd = formatIstDate(midnight);

            for (int i = 0; i < timetable.size(); i++) {
                Slot s = timetable.get(i);
                if (s.dayIndex != dayIdx || s.noSave || s.subjectFolder.isEmpty()) continue;

                long startMs = midnight + s.startMin * 60_000L;
                long endMs = midnight + s.endMin * 60_000L - 1L;
                long readyMs = midnight + s.endMin * 60_000L + EXPORT_DELAY_MS;
                if (nowMs >= readyMs) {
                    due.add(new DueExportWindow(
                            s.slotKey(ymd),
                            s.name,
                            s.pdfPrefix(),
                            s.subjectFolder,
                            ymd,
                            startMs,
                            endMs,
                            readyMs
                    ));
                }
            }
        }
        return due;
    }

    public static String describeCurrentAndNext(Context ctx, long nowMs) {
        ResolvedSlot cur = resolveActiveSlot(ctx, nowMs);
        if (cur.slot != null) {
            String suffix = cur.isNoSave ? " (NO SAVES)" : (" -> " + cur.folderName);
            return "Now: " + cur.periodName + " (" + formatMinutes12h(cur.slot.startMin)
                    + "–" + formatMinutes12h(cur.slot.endMin) + ")" + suffix;
        }
        return "Now: After-Hours / Unscheduled -> " + FOLDER_JUNK;
    }

    public static int calendarDowToDayIndex(int calDow) {
        switch (calDow) {
            case Calendar.MONDAY:    return 0;
            case Calendar.TUESDAY:   return 1;
            case Calendar.WEDNESDAY: return 2;
            case Calendar.THURSDAY:  return 3;
            case Calendar.FRIDAY:    return 4;
            default:                 return -1;
        }
    }

    public static String formatIstDate(long timeMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(timeMs));
    }

    public static String formatFileTimestamp(long timeMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(timeMs));
    }

    public static String formatPdfCreationTimestamp(long timeMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(timeMs));
    }

    public static String formatMinutes12h(int minuteOfDay) {
        int h24 = (minuteOfDay / 60) % 24;
        int m = minuteOfDay % 60;
        String ampm = h24 >= 12 ? "PM" : "AM";
        int h12 = h24 % 12;
        if (h12 == 0) h12 = 12;
        return String.format(Locale.US, "%d:%02d %s", h12, m, ampm);
    }

    public static String formatMinutes24h(int minuteOfDay) {
        int h24 = (minuteOfDay / 60) % 24;
        int m = minuteOfDay % 60;
        return String.format(Locale.US, "%02d:%02d", h24, m);
    }

    public static int parseHHMM(String text) {
        if (text == null) return -1;
        String[] parts = text.trim().split(":");
        if (parts.length != 2) return -1;
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static String sanitizeFolderName(String raw) {
        if (raw == null) return FOLDER_JUNK;
        String cleaned = raw.replaceAll("[^A-Za-z0-9 _-]", "").trim();
        return cleaned.isEmpty() ? FOLDER_JUNK : cleaned;
    }

    public static String sanitizeFileTag(String raw) {
        if (raw == null) return "Period";
        String cleaned = raw.trim().replaceAll("\\s+", "_").replaceAll("[^A-Za-z0-9_-]", "");
        return cleaned.isEmpty() ? "Period" : cleaned;
    }

    private static String cleanField(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }
}
