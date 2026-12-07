package com.classroom.liteboard.export;

import android.content.Context;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.schedule.PeriodSchedule;
import com.classroom.liteboard.storage.ExportLogDb;
import com.classroom.liteboard.storage.SlideRepository;
import com.classroom.liteboard.upload.UploadConfig;
import com.classroom.liteboard.upload.UploadQueueManager;
import com.classroom.liteboard.util.DailyFileLogger;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Alarm-free, touch-idle-aware background export & upload coordinator for dual-core ARM boards.
 * Yields automatically while the teacher is actively writing (waits for >= 3.5s touch idle)
 * so both Cortex-A73 cores stay dedicated to steady 45 fps vector ink rendering.
 */
public final class ExportCoordinator {
    public interface ActiveSlideProvider {
        SlideData snapshotLiveSlide();
    }

    public interface ExportCallback {
        void onExportFinished(boolean exported, String message);
    }

    private static final long TICK_INTERVAL_SECONDS = 60L;
    private static final long TOUCH_IDLE_THRESHOLD_MS = 3500L;
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static volatile long lastTouchActivityMs = 0L;
    private static volatile WeakReference<ActiveSlideProvider> activeProviderRef = new WeakReference<>(null);
    private static volatile ScheduledFuture<?> bgTickerFuture;

    private static final ScheduledExecutorService BG_EXEC = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LiteBoard-BgExport");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }
    });

    private ExportCoordinator() {}

    public static void markTouchActive() {
        lastTouchActivityMs = System.currentTimeMillis();
    }

    private static boolean isUserActivelyDrawing() {
        return (System.currentTimeMillis() - lastTouchActivityMs) < TOUCH_IDLE_THRESHOLD_MS;
    }

    public static void setActiveSlideProvider(ActiveSlideProvider provider) {
        activeProviderRef = new WeakReference<>(provider);
    }

    public static SlideData safeSnapshotLiveSlide() {
        try {
            ActiveSlideProvider p = activeProviderRef.get();
            return p != null ? p.snapshotLiveSlide() : null;
        } catch (Throwable e) {
            return null;
        }
    }

    public static synchronized void startSilentBackgroundMonitor(final Context context) {
        final Context appCtx = context.getApplicationContext();
        if (bgTickerFuture != null && !bgTickerFuture.isCancelled() && !bgTickerFuture.isDone()) {
            triggerSilentCheckNow(appCtx);
            return;
        }
        try {
            bgTickerFuture = BG_EXEC.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    if (isUserActivelyDrawing()) {
                        // Defer sweep by 5 seconds so dual-core A73 never stutters mid-stroke
                        try {
                            BG_EXEC.schedule(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isUserActivelyDrawing()) {
                                        runSilentBackgroundSweepBlocking(appCtx);
                                    }
                                }
                            }, 5L, TimeUnit.SECONDS);
                        } catch (Throwable ignored) {}
                        return;
                    }
                    runSilentBackgroundSweepBlocking(appCtx);
                }
            }, 5L, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    public static void triggerSilentCheckNow(final Context context) {
        final Context appCtx = context.getApplicationContext();
        try {
            BG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    if (!isUserActivelyDrawing()) {
                        runSilentBackgroundSweepBlocking(appCtx);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    public static void runSilentBackgroundSweepBlocking(Context context) {
        final Context appCtx = context.getApplicationContext();
        if (!BUSY.compareAndSet(false, true)) return;
        try {
            SlideRepository repo = SlideRepository.getInstance(appCtx);
            ExportLogDb db = ExportLogDb.getInstance(appCtx);
            repo.flushPendingIoBlocking(1500L);

            long nowMs = System.currentTimeMillis();
            for (PeriodSchedule.DueExportWindow win : PeriodSchedule.listDuePeriodExportWindows(appCtx, nowMs)) {
                exportPeriodWindowIfNeeded(appCtx, repo, db, win);
            }

            if (PeriodSchedule.isWorkingDayIst(nowMs)) {
                long junkCutoff = nowMs - PeriodSchedule.EXPORT_DELAY_MS;
                List<File> junkFiles = repo.listUnexportedJunkFiles(db, junkCutoff);
                if (!junkFiles.isEmpty()) {
                    bundleAndQueueFiles(appCtx, repo, db, junkFiles,
                            PeriodSchedule.FOLDER_JUNK, PeriodSchedule.LABEL_JUNK,
                            "junk_" + PeriodSchedule.formatIstDate(nowMs));
                }
            }

            if (UploadConfig.isBridgeConfigured(appCtx)) {
                db.promoteLocalAndFailedToPending();
                UploadQueueManager.tryUploadPendingAsync(appCtx);
            }
        } catch (Throwable ignored) {
        } finally {
            BUSY.set(false);
        }
    }

    public static void runManualExportAsync(final Context context, final ExportCallback callback) {
        final Context appCtx = context.getApplicationContext();
        try {
            BG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    String msg = runManualExportBlocking(appCtx);
                    if (callback != null) {
                        try { callback.onExportFinished(msg.startsWith("Exported"), msg); } catch (Throwable ignored) {}
                    }
                }
            });
        } catch (Throwable e) {
            if (callback != null) {
                try { callback.onExportFinished(false, "Export busy"); } catch (Throwable ignored) {}
            }
        }
    }

    private static String runManualExportBlocking(Context appCtx) {
        if (!BUSY.compareAndSet(false, true)) return "Export already running";
        try {
            SlideRepository repo = SlideRepository.getInstance(appCtx);
            ExportLogDb db = ExportLogDb.getInstance(appCtx);
            repo.flushPendingIoBlocking(2000L);

            long nowMs = System.currentTimeMillis();
            SlideData live = safeSnapshotLiveSlide();
            if (live != null && live.hasVisibleInk() && (live.isFinalized || !PeriodSchedule.isNoSaveNow(appCtx, nowMs))) {
                repo.saveSlideBlocking(live, !live.isFinalized);
            }

            int exportedCount = 0;
            for (PeriodSchedule.DueExportWindow win : PeriodSchedule.listDuePeriodExportWindows(appCtx, nowMs)) {
                if (exportPeriodWindowIfNeeded(appCtx, repo, db, win)) exportedCount++;
            }

            PeriodSchedule.ResolvedSlot active = PeriodSchedule.resolveActiveSlot(appCtx, nowMs);
            if (!active.isNoSave && active.slot != null) {
                java.util.Calendar cal = java.util.Calendar.getInstance(PeriodSchedule.IST);
                cal.setTimeInMillis(nowMs);
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                cal.set(java.util.Calendar.MINUTE, 0);
                cal.set(java.util.Calendar.SECOND, 0);
                cal.set(java.util.Calendar.MILLISECOND, 0);
                long midnight = cal.getTimeInMillis();
                List<File> curFiles = repo.listSubjectFilesForWindow(active.folderName,
                        midnight + active.slot.startMin * 60_000L,
                        midnight + active.slot.endMin * 60_000L - 1L);
                if (hasAnyUnexported(db, curFiles)) {
                    if (bundleAndQueueFiles(appCtx, repo, db, curFiles, active.folderName,
                            active.slot.pdfPrefix(), active.slot.slotKey(PeriodSchedule.formatIstDate(nowMs)))) {
                        exportedCount++;
                    }
                }
            }

            List<File> junkFiles = repo.listUnexportedJunkFiles(db, nowMs + 1000L);
            if (!junkFiles.isEmpty()) {
                if (bundleAndQueueFiles(appCtx, repo, db, junkFiles,
                        PeriodSchedule.FOLDER_JUNK, PeriodSchedule.LABEL_JUNK,
                        "junk_manual_" + PeriodSchedule.formatIstDate(nowMs))) {
                    exportedCount++;
                }
            }

            if (UploadConfig.isBridgeConfigured(appCtx)) {
                db.promoteLocalAndFailedToPending();
                UploadQueueManager.tryUploadPendingAsync(appCtx);
            }
            return exportedCount > 0 ? ("Exported " + exportedCount + " PDF bundle(s) to FinalPDFs")
                    : "No new unexported slides found";
        } catch (Throwable e) {
            DailyFileLogger.logAsync(appCtx, "Manual", "-", "EXPORT_ERROR", e.getClass().getSimpleName());
            return "Export failed: " + e.getMessage();
        } finally {
            BUSY.set(false);
        }
    }

    private static boolean exportPeriodWindowIfNeeded(Context appCtx, SlideRepository repo,
                                                      ExportLogDb db, PeriodSchedule.DueExportWindow win) {
        List<File> files = repo.listSubjectFilesForWindow(win.subjectFolder, win.windowStartMs, win.windowEndMs);
        if (files.isEmpty() || !hasAnyUnexported(db, files)) return false;
        return bundleAndQueueFiles(appCtx, repo, db, files, win.subjectFolder, win.pdfPrefix, win.slotKey);
    }

    private static boolean hasAnyUnexported(ExportLogDb db, List<File> files) {
        if (files == null || files.isEmpty()) return false;
        for (File f : files) {
            if (!db.isSlideFileAlreadyExported(f.getAbsolutePath(), f.lastModified())) return true;
        }
        return false;
    }

    private static boolean bundleAndQueueFiles(Context appCtx, SlideRepository repo, ExportLogDb db,
                                               List<File> files, String subjectFolder,
                                               String pdfPrefix, String slotKey) {
        try {
            PdfExporter.ExportResult res = PdfExporter.exportSlideFiles(appCtx, repo, files, subjectFolder, pdfPrefix);
            if (res == null) return false;
            db.markSlideFilesExported(res.exportedFiles);
            if (db.hasPendingOrUploadedSha(res.sha256)) {
                DailyFileLogger.logAsync(appCtx, pdfPrefix, res.file.getName(), "DUPLICATE_PDF_SKIPPED", "");
                return false;
            }
            String status = UploadConfig.isBridgeConfigured(appCtx)
                    ? ExportLogDb.STATUS_PENDING : ExportLogDb.STATUS_LOCAL_ONLY;
            db.insertExport(res.file.getName(), res.file.getAbsolutePath(), pdfPrefix,
                    slotKey, res.pageCount, res.sha256, status);
            DailyFileLogger.logAsync(appCtx, pdfPrefix, res.file.getName(), "PDF_CREATED_" + status, "");
            return true;
        } catch (Throwable e) {
            DailyFileLogger.logAsync(appCtx, pdfPrefix, "-", "EXPORT_ERROR", e.getClass().getSimpleName());
            return false;
        }
    }
}
