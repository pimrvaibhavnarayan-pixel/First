package com.classroom.liteboard.util;

import android.content.Context;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.schedule.PeriodSchedule;
import com.classroom.liteboard.storage.SlideRepository;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

public final class CrashGuard {
    private static volatile boolean installed = false;
    private CrashGuard() {}

    public static void install(final Context context) {
        if (installed) return;
        installed = true;
        final Context appCtx = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    SlideData live = ExportCoordinator.safeSnapshotLiveSlide();
                    if (live != null && live.hasVisibleInk()) {
                        long now = System.currentTimeMillis();
                        if (live.isFinalized || !PeriodSchedule.isNoSaveNow(appCtx, now)) {
                            SlideRepository.getInstance(appCtx).saveSlideBlocking(live, !live.isFinalized);
                        }
                    }
                } catch (Throwable ignored) {}
                try {
                    File crashFile = new File(DailyFileLogger.resolveLogsDir(appCtx), "crash_log.txt");
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US);
                    sdf.setTimeZone(TimeZone.getTimeZone("Asia/Kolkata"));
                    try (PrintWriter pw = new PrintWriter(new FileWriter(crashFile, true))) {
                        pw.println("=== CRASH " + sdf.format(new Date()) + " thread=" + t.getName() + " ===");
                        e.printStackTrace(pw);
                        pw.println();
                        pw.flush();
                    }
                } catch (Throwable ignored) {}
                if (previous != null) previous.uncaughtException(t, e);
            }
        });
    }
}
