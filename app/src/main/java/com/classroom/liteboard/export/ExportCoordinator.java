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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Alarm-free, silent, ultra-low-RAM background coordinator for LiteBoard_Final_1.
 *
 * How it works without AlarmManager or annoying export popups:
 * - Runs a single MIN_PRIORITY daemon ticker every 60 seconds while the app process is alive
 *   (plus immediate silent checks on app start, resume, and network reconnect).
 * - 15 minutes after any savable period ends (even if currently inside a NO SAVES break!),
 *   bundles all unexported .slb files (INCLUDING deleted_*.slb) from that period's [start, end]
 *   window into /sdcard/SensesNotes/FinalPDFs/<period>_<pdfCreationTimestamp>.pdf and queues
 *   for Google Drive upload.
 * - On Mon-Fri working days as soon as the app runs, bundles any unexported OtherTeacherJunk
 *   .slb files (including deleted_*.slb) into otherTeacherJunk_<timestamp>.pdf and queues them
 *   for Google Drive upload so NOTHING is ever skipped.
 * - Strictly prevents duplicate Drive uploads via exported_slides + SHA-256 deduplication.
 */
public final class ExportCoordinator {
    public interface ActiveSlideProvider {
        SlideData snapshotLiveSlide();
    }

    public interface ExportCallback {
        void onExportFinished(boolean exported, String message);
    }

    private static final long TICK_INTERVAL_SECONDS = 60L;
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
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

    /**
     * Starts the lightweight alarm-free 60-second background monitor while the app is alive.
     */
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
                    runSilentBackgroundSweepBlocking(appCtx);
                }
            }, 5L, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    public static void triggerSilentCheckNow(final Context context) {
        final Context appCtx = context.getApplicationContext();
        try {
            BG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    runSilentBackgroundSweepBlocking(appCtx);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * Silent background sweep:
     * 1) Checks all savable periods whose (periodEnd + 15 min) has passed -> exports to FinalPDFs & queues upload.
     * 2) On Mon-Fri working days, sweeps all OtherTeacherJunk slides (>15 min old or from prior days) -> exports & queues upload.
     * 3) Triggers UploadQueueManager if online.
     * Never shows popups or interrupts the teacher.
     */
    public static void runSilentBackgroundSweepBlocking(Context context) {
        final Context appCtx = context.getApplicationContext();
        if (!BUSY.compareAndSet(false, true)) return;
        try {
            SlideRepository repo = SlideRepository.getInstance(appCtx);
            ExportLogDb db = ExportLogDb.getInstance(appCtx);
            repo.flushPendingIoBlocking(1500L);

            long nowMs = System.currentTimeMillis();

            // 1. Due periods (periodEnd + 15 minutes has passed)
            List<PeriodSchedule.DueExportWindow> dueWindows = PeriodSchedule.listDuePeriodExportWindows(appCtx, nowMs);
            for (int i = 0; i < dueWindows.size(); i++) {
                PeriodSchedule.DueExportWindow win = dueWindows.get(i);
                exportPeriodWindowIfNeeded(appCtx, repo, db, win);
            }

            // 2. Mon-Fri working day: bundle & upload ALL unexported OtherTeacherJunk slides (nothing skipped!)
            if (PeriodSchedule.isWorkingDayIst(nowMs)) {
                long junkCutoff = nowMs - PeriodSchedule.EXPORT_DELAY_MS;
                List<File> junkFiles = repo.listUnexportedJunkFiles(db, junkCutoff);
                if (!junkFiles.isEmpty()) {
                    bundleAndQueueFiles(appCtx, repo, db, junkFiles,
                            PeriodSchedule.FOLDER_JUNK, PeriodSchedule.LABEL_JUNK,
                            "junk_" + PeriodSchedule.formatIstDate(nowMs));
                }
            }

            // 3. Kick off background upload if bridge is configured & online
            if (UploadConfig.isBridgeConfigured(appCtx)) {
                db.promoteLocalAndFailedToPending();
                UploadQueueManager.tryUploadPendingAsync(appCtx);
            }
        } catch (Throwable ignored) {
        } finally {
            BUSY.set(false);
        }
    }

    /**
     * Explicit teacher-triggered manual export inside PIN 1422 Export settings.
     */
    public static void runManualExportAsync(final Context context, final ExportCallback callback) {
        final Context appCtx = context.getApplicationContext();
        try {
            BG_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    String msg = runManualExportBlocking(appCtx);
                    if (callback != null) {
                        try {
                            callback.onExportFinished(msg.startsWith("Exported"), msg);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable e) {
            if (callback != null) {
                try {
                    callback.onExportFinished(false, "Export busy");
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String runManualExportBlocking(Context appCtx) {
        if (!BUSY.compareAndSet(false, true)) {
            return "Export already running";
        }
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

            // Export any due past periods first
            List<PeriodSchedule.DueExportWindow> due = PeriodSchedule.listDuePeriodExportWindows(appCtx, nowMs);
            for (int i = 0; i < due.size(); i++) {
                if (exportPeriodWindowIfNeeded(appCtx, repo, db, due.get(i))) {
                    exportedCount++;
                }
            }

            // Export currently active period if it has unexported slides
            PeriodSchedule.ResolvedSlot active = PeriodSchedule.resolveActiveSlot(appCtx, nowMs);
            if (!active.isNoSave && active.slot != null) {
                java.util.Calendar cal = java.util.Calendar.getInstance(PeriodSchedule.IST);
                cal.setTimeInMillis(nowMs);
                cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                cal.set(java.util.Calendar.MINUTE, 0);
                cal.set(java.util.Calendar.SECOND, 0);
                cal.set(java.util.Calendar.MILLISECOND, 0);
                long midnight = cal.getTimeInMillis();
                long startMs = midnight + active.slot.startMin * 60_000L;
                long endMs = midnight + active.slot.endMin * 60_000L - 1L;
                List<File> curFiles = repo.listSubjectFilesForWindow(active.folderName, startMs, endMs);
                if (hasAnyUnexported(db, curFiles)) {
                    if (bundleAndQueueFiles(appCtx, repo, db, curFiles, active.folderName,
                            active.slot.pdfPrefix(), active.slot.slotKey(PeriodSchedule.formatIstDate(nowMs)))) {
                        exportedCount++;
                    }
                }
            }

            // Export any unexported OtherTeacherJunk slides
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

            if (exportedCount > 0) {
                return "Exported " + exportedCount + " PDF bundle(s) to FinalPDFs";
            }
            return "No new unexported slides found";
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
        if (files.isEmpty()) return false;
        if (!hasAnyUnexported(db, files)) return false;
        return bundleAndQueueFiles(appCtx, repo, db, files, win.subjectFolder, win.pdfPrefix, win.slotKey);
    }

    private static boolean hasAnyUnexported(ExportLogDb db, List<File> files) {
        if (files == null || files.isEmpty()) return false;
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            if (!db.isSlideFileAlreadyExported(f.getAbsolutePath(), f.lastModified())) {
                return true;
            }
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

            // Strict duplicate prevention: never enqueue/upload identical PDF content twice
            if (db.hasPendingOrUploadedSha(res.sha256)) {
                DailyFileLogger.logAsync(appCtx, pdfPrefix, res.file.getName(), "DUPLICATE_PDF_SKIPPED", "");
                return false;
            }

            // ALL PDFs (including otherTeacherJunk & PDFs with deleted slides) enter Drive upload queue!
            String status = UploadConfig.isBridgeConfigured(appCtx)
                    ? ExportLogDb.STATUS_PENDING
                    : ExportLogDb.STATUS_LOCAL_ONLY;

            db.insertExport(
                    res.file.getName(),
                    res.file.getAbsolutePath(),
                    pdfPrefix,
                    slotKey,
                    res.pageCount,
                    res.sha256,
                    status
            );
            DailyFileLogger.logAsync(appCtx, pdfPrefix, res.file.getName(), "PDF_CREATED_" + status, "");
            return true;
        } catch (Throwable e) {
            DailyFileLogger.logAsync(appCtx, pdfPrefix, "-", "EXPORT_ERROR", e.getClass().getSimpleName());
            return false;
        }
    }
}
