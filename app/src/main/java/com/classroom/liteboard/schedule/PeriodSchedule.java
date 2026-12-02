package com.classroom.liteboard.schedule;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.upload.UploadConfig;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Manages the exact Monday-Friday IST schedule:
 *   Period1          : 10:35 AM IST  -> YYYY-MM-DD_Period1.pdf
 *   Period2          : 11:15 AM IST  -> YYYY-MM-DD_Period2.pdf
 *   Period3          :  1:00 PM IST  -> YYYY-MM-DD_Period3.pdf
 *   Period4          :  2:30 PM IST  -> YYYY-MM-DD_Period4.pdf
 *   Period5          :  3:10 PM IST  -> YYYY-MM-DD_Period5.pdf
 *   otherTeacherJunk :  4:45 PM IST  -> YYYY-MM-DD_otherTeacherJunk.pdf (plus auto-sweep on boot/before Period1)
 */
public final class PeriodSchedule {
    public static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");
    public static final String EXTRA_PERIOD_LABEL = "period_label";
    public static final String EXTRA_SLOT_MS = "slot_ms";
    public static final String LABEL_JUNK = "otherTeacherJunk";

    // Cutoff after Period 5 (3:10 PM IST = 15*60 + 10 = 910 min; anything >= 15:11 IST is after-hours junk)
    private static final int REGULAR_END_MINUTE_OF_DAY = 15 * 60 + 10;
    private static final int ALARM_REQUEST_CODE = 751000;

    public static final int[][] SLOTS = {
            {10, 35},
            {11, 15},
            {13,  0},
            {14, 30},
            {15, 10},
            {16, 45} // Daily after-hours sweep for otherTeacherJunk
    };

    public static final String[] SLOT_LABELS = {
            "Period1",
            "Period2",
            "Period3",
            "Period4",
            "Period5",
            LABEL_JUNK
    };

    public static final class NextSlot {
        public final long triggerAtMs;
        public final String label;

        public NextSlot(long triggerAtMs, String label) {
            this.triggerAtMs = triggerAtMs;
            this.label = label;
        }
    }

    private PeriodSchedule() {}

    public static String formatIstDate(long timeMs) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(IST);
        return sdf.format(new Date(timeMs));
    }

    /**
     * Returns true if the timestamp falls on Saturday/Sunday OR strictly after 3:10 PM IST (15:11+).
     */
    public static boolean isAfterHoursOrWeekend(long timeMs) {
        Calendar cal = Calendar.getInstance(IST);
        cal.setTimeInMillis(timeMs);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
            return true;
        }
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return minuteOfDay > REGULAR_END_MINUTE_OF_DAY;
    }

    public static NextSlot computeNextSlot(long nowMs) {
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
            for (int i = 0; i < SLOTS.length; i++) {
                Calendar candidate = (Calendar) day.clone();
                candidate.set(Calendar.HOUR_OF_DAY, SLOTS[i][0]);
                candidate.set(Calendar.MINUTE, SLOTS[i][1]);
                candidate.set(Calendar.SECOND, 0);
                candidate.set(Calendar.MILLISECOND, 0);
                if (candidate.getTimeInMillis() > nowMs + 1000L) {
                    return new NextSlot(candidate.getTimeInMillis(), SLOT_LABELS[i]);
                }
            }
        }
        return new NextSlot(nowMs + 24L * 3600_000L, "Period1");
    }

    public static NextSlot scheduleNextAlarm(Context context) {
        Context appCtx = context.getApplicationContext();
        NextSlot next = computeNextSlot(System.currentTimeMillis());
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

    /**
     * Recovers missed slots (including sweeping yesterday's after-3:10 PM slides into
     * {date}_otherTeacherJunk.pdf before Period 1 starts).
     */
    public static void catchUpMissedSlotIfNeeded(Context context) {
        Context appCtx = context.getApplicationContext();
        // Always sweep any leftover prior-day / weekend / post-3:10 PM junk slides first
        ExportCoordinator.sweepJunkAsync(appCtx);

        long nowMs = System.currentTimeMillis();
        Calendar now = Calendar.getInstance(IST);
        now.setTimeInMillis(nowMs);
        int dow = now.get(Calendar.DAY_OF_WEEK);
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) {
            return;
        }
        long lastProcessed = UploadConfig.getLastProcessedSlotMs(appCtx);
        long mostRecentSlotMs = 0L;
        String mostRecentLabel = null;

        for (int i = 0; i < SLOTS.length; i++) {
            Calendar slot = (Calendar) now.clone();
            slot.set(Calendar.HOUR_OF_DAY, SLOTS[i][0]);
            slot.set(Calendar.MINUTE, SLOTS[i][1]);
            slot.set(Calendar.SECOND, 0);
            slot.set(Calendar.MILLISECOND, 0);
            long t = slot.getTimeInMillis();
            if (t <= nowMs && t > mostRecentSlotMs) {
                mostRecentSlotMs = t;
                mostRecentLabel = SLOT_LABELS[i];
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
