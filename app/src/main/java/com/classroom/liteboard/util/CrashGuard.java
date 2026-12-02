package com.classroom.liteboard.util;

import android.content.Context;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.export.PdfExporter;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.storage.SlideRepository;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Last-resort crash handler: saves the active slide and writes a diagnostic stack trace
 * to /sdcard/SensesNotes/crash_log.txt before letting Android finish the process cleanly.
 */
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
                    // Best-effort save of the teacher's live slide so zero writing is lost
                    SlideData live = ExportCoordinator.safeSnapshotLiveSlide();
                    if (live != null) {
                        SlideRepository.getInstance(appCtx).saveSlideBlocking(live);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    File outbox = PdfExporter.resolveOutboxDir(appCtx);
                    File logDir = outbox.getParentFile() != null ? outbox.getParentFile() : outbox;
                    if (!logDir.exists()) logDir.mkdirs();
                    File crashFile = new File(logDir, "crash_log.txt");
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US);
                    sdf.setTimeZone(TimeZone.getTimeZone("Asia/Kolkata"));
                    try (PrintWriter pw = new PrintWriter(new FileWriter(crashFile, true))) {
                        pw.println("=== CRASH " + sdf.format(new Date()) + " thread=" + t.getName() + " ===");
                        e.printStackTrace(pw);
                        pw.println();
                        pw.flush();
                    }
                } catch (Throwable ignored) {
                }
                if (previous != null) {
                    previous.uncaughtException(t, e);
                }
            }
        });
    }
}
