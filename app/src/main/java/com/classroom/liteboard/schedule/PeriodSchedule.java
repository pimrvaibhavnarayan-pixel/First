package com.classroom.liteboard.schedule;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.upload.UploadConfig;
import com.classroom.liteboard.util.AppPrefs;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Manages the customizable Monday-Friday IST period schedule (stored in AppPrefs).
 * Default slots:
 *   Period1          : 10:35 AM IST  (window 00:00 -> 10:35)
 *   Period2          : 11:15 AM IST  (window 10:35 -> 11:15)
 *   Period3          :  1:00 PM IST  (window 11:15 -> 13:00)
 *   Period4          :  2:30 PM IST  (window 13:00 -> 14:30)
 *   Period5          :  3:10 PM IST  (window 14:30 -> 15:10)
 *   otherTeacherJunk :  P5 + 95 min  (default 16:45 IST, anything after P5 or Sat-Sun)
 */
public final class PeriodSchedule {
    public static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");
    public static final String EXTRA_PERIOD_LABEL = "period_label";
    public static final String EXTRA_SLOT_MS = "slot_ms";
    public static final String LABEL_JUNK = "otherTeacherJunk";
    public static final String FOLDER_JUNK = "OtherTeacherJunk";

    public static final String[] PERIOD_LABELS = {
            "Period1", "Period2", "Period3", "Period4", "Period5"
    };

    private static final int ALARM_REQUEST_CODE = 751000;

    public static final class NextSlot {
        public final long triggerAtMs;
        public final String label;

        public NextSlot(long triggerAtMs, String label) {
            this.triggerAtMs = triggerAtMs;
            this.label = label;
        }
    }

    public static final class TimeWindow {
        public final long startMs;
        public final long endMs;
        public final String periodFolder;
        public final String istDateYmd;

        public TimeWindow(long startMs, long endMs, String periodFolder, String istDateYmd) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.periodFolder = periodFolder;
            this.istDateYmd = istDateYmd;
        }
    }

    private PeriodSchedule() {}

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

    /**
     * Parses "HH:MM" (24-hour) into minutes from midnight, or returns -1 if invalid.
     */
    public static int parseHHMM(String text) {
        if (text == null) return -1;
        String t = text.trim();
        String[] parts = t.split(":");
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

    /**
     * Returns the fixed period folder ("Period1".."Period5" or "OtherTeacherJunk") for a given timestamp.
     */
    public static String resolvePeriodFolder(Context ctx, long timeMs) {
        Calendar cal = Calendar.getInstance(IST);
        cal.setTimeInMillis(timeMs);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
            return FOLDER_JUNK;
        }
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        int[] pMins = AppPrefs.getPeriodMinutes(ctx);
        for (int i = 0; i < 5; i++) {
            if (minuteOfDay <= pMins[i]) {
                return PERIOD_LABELS[i];
            }
        }
        return FOLDER_JUNK;
    }

    public static boolean isAfterHoursOrWeekend(Context ctx, long timeMs) {
        return FOLDER_JUNK.equals(resolvePeriodFolder(ctx, timeMs));
    }

    /**
     * Computes the exact [startMs, endMs] IST window for a given period label on the day of referenceMs.
     */
    public static TimeWindow computeWindowForPeriod(Context ctx, String periodLabel, long referenceMs) {
        int[] pMins = AppPrefs.getPeriodMinutes(ctx);
        Calendar dayStart = Calendar.getInstance(IST);
        dayStart.setTimeInMillis(referenceMs);
        dayStart.set(Calendar.HOUR_OF_DAY, 0);
        dayStart.set(Calendar.MINUTE, 0);
        dayStart.set(Calendar.SECOND, 0);
        dayStart.set(Calendar.MILLISECOND, 0);
        long midnight = dayStart.getTimeInMillis();
        String ymd = formatIstDate(referenceMs);

        for (int i = 0; i < 5; i++) {
            if (PERIOD_LABELS[i].equals(periodLabel)) {
                long start = (i == 0) ? midnight : (midnight + pMins[i - 1] * 60_000L);
                long end = midnight + pMins[i] * 60_000L + 59_999L;
                return new TimeWindow(start, end, PERIOD_LABELS[i], ymd);
            }
        }
        // Junk window: anything after Period 5 until end of day
        long start = midnight + pMins[4] * 60_000L + 60_000L;
        long end = midnight + 24L * 3600_000L - 1L;
        return new TimeWindow(start, end, FOLDER_JUNK, ymd);
    }

    public static NextSlot computeNextSlot(Context ctx, long nowMs) {
        int[] pMins = AppPrefs.getPeriodMinutes(ctx);
        int junkMin = Math.min(23 * 60 + 45, pMins[4] + 95);
        int[] allMins = {pMins[0], pMins[1], pMins[2], pMins[3], pMins[4], junkMin};
        String[] allLabels = {"Period1", "Period2", "Period3", "Period4", "Period5", LABEL_JUNK};

        Calendar cal = Calendar.getInstance(IST);
        cal.setTimeInMillis(nowMs);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);

        for (int dayOffset = 0; dayOffset < 8; dayOffset++) {
            Calendar day = (Calendar) cal.clone();
            day.add(Calendar.DAY_OF_YEAR, dayOffset);
            int dow = day.get(Calendar.DAY_OF_WEEK);
            if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
                continue;
            }
            for (int i = 0; i < allMins.length; i++) {
                Calendar candidate = (Calendar) day.clone();
                candidate.set(Calendar.HOUR_OF_DAY, allMins[i] / 60);
                candidate.set(Calendar.MINUTE, allMins[i] % 60);
                candidate.set(Calendar.SECOND, 0);
                candidate.set(Calendar.MILLISECOND, 0);
                if (candidate.getTimeInMillis() > nowMs + 1000L) {
                    return new NextSlot(candidate.getTimeInMillis(), allLabels[i]);
                }
            }
        }
        return new NextSlot(nowMs + 24L * 3600_000L, "Period1");
    }

    public static NextSlot scheduleNextAlarm(Context context) {
        Context appCtx = context.getApplicationContext();
        NextSlot next = computeNextSlot(appCtx, System.currentTimeMillis());
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return next;

            Intent intent = new Intent(appCtx, ScheduleAlarmReceiver.class);
            intent.putExtra(EXTRA_PERIOD_LABEL, next.label);
            intent.putExtra(EXTRA_SLOT_MS, next.triggerAtMs);

            PendingIntent pi = PendingIntent.getBroadcast(
                    appCtx,
                    ALARM_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.triggerAtMs, pi);
            } catch (SecurityException e) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.triggerAtMs, pi);
            }
        } catch (Throwable ignored) {
        }
        return next;
    }

    public static void catchUpMissedSlotIfNeeded(Context context) {
        Context appCtx = context.getApplicationContext();
        ExportCoordinator.sweepJunkAsync(appCtx);

        long nowMs = System.currentTimeMillis();
        Calendar now = Calendar.getInstance(IST);
        now.setTimeInMillis(nowMs);
        int dow = now.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
            return;
        }
        int[] pMins = AppPrefs.getPeriodMinutes(appCtx);
        int junkMin = Math.min(23 * 60 + 45, pMins[4] + 95);
        int[] allMins = {pMins[0], pMins[1], pMins[2], pMins[3], pMins[4], junkMin};
        String[] allLabels = {"Period1", "Period2", "Period3", "Period4", "Period5", LABEL_JUNK};

        long lastProcessed = UploadConfig.getLastProcessedSlotMs(appCtx);
        long mostRecentSlotMs = 0L;
        String mostRecentLabel = null;

        for (int i = 0; i < allMins.length; i++) {
            Calendar slot = (Calendar) now.clone();
            slot.set(Calendar.HOUR_OF_DAY, allMins[i] / 60);
            slot.set(Calendar.MINUTE, allMins[i] % 60);
            slot.set(Calendar.SECOND, 0);
            slot.set(Calendar.MILLISECOND, 0);
            long t = slot.getTimeInMillis();
            if (t <= nowMs && t > mostRecentSlotMs) {
                mostRecentSlotMs = t;
                mostRecentLabel = allLabels[i];
            }
        }

        if (mostRecentSlotMs > 0L && mostRecentSlotMs > lastProcessed) {
            UploadConfig.setLastProcessedSlotMs(appCtx, mostRecentSlotMs);
            ExportCoordinator.runExportAsync(appCtx, mostRecentLabel, null);
        }
    }

    public static String formatIst(long timeMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("EEE dd MMM, hh:mm a 'IST'", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(timeMs));
    }
}
