package com.classroom.liteboard.util;

import android.content.Context;
import android.os.Environment;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Writes compact daily operational .txt logs to /sdcard/SensesNotes/Logs/YYYY-MM-DD_log.txt
 * (accessible via the board's password-protected File Manager, never shown in normal UI).
 * Automatically rotates out log files older than 14 days to protect storage.
 */
public final class DailyFileLogger {
    private static final TimeZone IST = TimeZone.getTimeZone("Asia/Kolkata");
    private static final long RETENTION_MS = 14L * 24L * 3600_000L;
    private static final long MAX_DAILY_LOG_BYTES = 256L * 1024L; // 256 KB cap per day

    private static final ExecutorService LOG_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LiteBoard-DailyLog");
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }
    });

    private DailyFileLogger() {}

    public static File resolveLogsDir(Context context) {
        File publicDir = new File(Environment.getExternalStorageDirectory(), "SensesNotes/Logs");
        if (canWriteDir(publicDir)) {
            return publicDir;
        }
        File appDir = new File(context.getApplicationContext().getExternalFilesDir(null), "SensesNotes/Logs");
        if (!appDir.exists()) {
            appDir.mkdirs();
        }
        return appDir;
    }

    public static File getTodayLogFile(Context context) {
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        dayFmt.setTimeZone(IST);
        return new File(resolveLogsDir(context), dayFmt.format(new Date()) + "_log.txt");
    }

    public static void logAsync(final Context context, final String period, final String pdfName,
                                final String status, final String errorType) {
        final Context appCtx = context.getApplicationContext();
        try {
            LOG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    writeLineBlocking(appCtx, period, pdfName, status, errorType);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void writeLineBlocking(Context appCtx, String period, String pdfName,
                                                      String status, String errorType) {
        try {
            File dir = resolveLogsDir(appCtx);
            pruneOldLogs(dir);

            Date now = new Date();
            SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            dayFmt.setTimeZone(IST);
            SimpleDateFormat tsFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US);
            tsFmt.setTimeZone(IST);

            File logFile = new File(dir, dayFmt.format(now) + "_log.txt");
            boolean append = !logFile.exists() || logFile.length() < MAX_DAILY_LOG_BYTES;

            String p = sanitize(period);
            String f = sanitize(pdfName);
            String s = sanitize(status);
            String e = sanitize(errorType);

            String line = tsFmt.format(now) + " | " + p + " | " + f + " | " + s
                    + (e.isEmpty() ? "" : " | " + e);

            try (PrintWriter pw = new PrintWriter(new FileWriter(logFile, append))) {
                pw.println(line);
                pw.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void pruneOldLogs(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - RETENTION_MS;
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (f.isFile() && f.getName().endsWith("_log.txt") && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').replace('|', '/').trim();
    }

    private static boolean canWriteDir(File dir) {
        try {
            if (!dir.exists() && !dir.mkdirs()) return false;
            File probe = new File(dir, ".write_test");
            if (probe.createNewFile()) {
                probe.delete();
                return true;
            }
            return dir.canWrite();
        } catch (Throwable e) {
            return false;
        }
    }
}
