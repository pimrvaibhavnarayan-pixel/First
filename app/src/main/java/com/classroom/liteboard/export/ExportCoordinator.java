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
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates period-folder-based PDF bundling, daily .txt logging, and offline upload queueing.
 * - Period folders (/sdcard/SensesNotes/Periods/Period1..5) are the source of truth.
 * - Includes deleted_*.slb recovery snapshots in the generated PDF.
 * - Never uploads raw .slb files; uploads only the final generated PDF.
 */
public final class ExportCoordinator {
    public interface ActiveSlideProvider {
        SlideData snapshotLiveSlide();
    }

    public interface ExportCallback {
        void onExportFinished(boolean exported, String message);
    }

    private static final AtomicBoolean BUSY = new AtomicBoolean(false);
    private static volatile WeakReference<ActiveSlideProvider> activeProviderRef = new WeakReference<>(null);
    private static final ExecutorService EXPORT_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LiteBoard-PdfExport");
            t.setPriority(Thread.MIN_PRIORITY + 1);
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

    public static void sweepJunkAsync(final Context context) {
        final Context appCtx = context.getApplicationContext();
        try {
            EXPORT_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    if (!BUSY.compareAndSet(false, true)) return;
                    try {
                        SlideRepository repo = SlideRepository.getInstance(appCtx);
                        repo.flushPendingIoBlocking();
                        sweepJunkSlidesBlocking(appCtx, repo);
                    } catch (Throwable ignored) {
                    } finally {
                        BUSY.set(false);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public static void runExportAsync(final Context context, final String periodLabel, final ExportCallback callback) {
        final Context appCtx = context.getApplicationContext();
        try {
            EXPORT_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    String msg = runExportBlocking(appCtx, periodLabel);
                    if (callback != null) {
                        try {
                            callback.onExportFinished(msg.startsWith("Saved "), msg);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable e) {
            if (callback != null) {
                try {
                    callback.onExportFinished(false, "Export queue unavailable");
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static String runExportBlocking(Context context, String periodLabel) {
        Context appCtx = context.getApplicationContext();
        if (!BUSY.compareAndSet(false, true)) {
            return "Export already in progress";
        }
        try {
            SlideRepository repo = SlideRepository.getInstance(appCtx);
            ExportLogDb db = ExportLogDb.getInstance(appCtx);

            // 1. Flush queued I/O and save active slide (even if <15 strokes, if it has ink)
            repo.flushPendingIoBlocking();
            SlideData liveSnapshot = safeSnapshotLiveSlide();
            if (liveSnapshot != null && liveSnapshot.hasVisibleInk()) {
                repo.saveSlideBlocking(liveSnapshot, !liveSnapshot.isFinalized);
            }

            long nowMs = System.currentTimeMillis();
            String todayIst = PeriodSchedule.formatIstDate(nowMs);

            // 2. Sweep any after-hours / weekend junk slides into {date}_otherTeacherJunk.pdf
            int junkPages = sweepJunkSlidesBlocking(appCtx, repo);

            boolean isJunkTrigger = PeriodSchedule.LABEL_JUNK.equals(periodLabel)
                    || ("Manual".equals(periodLabel) && PeriodSchedule.isAfterHoursOrWeekend(appCtx, nowMs));
            if (isJunkTrigger) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                if (junkPages > 0) {
                    return "Saved " + todayIst + "_" + PeriodSchedule.LABEL_JUNK + ".pdf (" + junkPages + " pages)";
                }
                return "No after-hours slides to export";
            }

            // 3. Resolve the target period folder and time window [periodStart, periodEnd]
            String resolvedPeriod = "Manual".equals(periodLabel)
                    ? PeriodSchedule.resolvePeriodFolder(appCtx, nowMs)
                    : periodLabel;
            PeriodSchedule.TimeWindow win = PeriodSchedule.computeWindowForPeriod(appCtx, resolvedPeriod, nowMs);

            List<File> periodFiles = repo.listPeriodFolderFilesForWindow(win.periodFolder, win.startMs, win.endMs);
            if (periodFiles.isEmpty()) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                return "No new non-blank slides for " + resolvedPeriod;
            }

            // Check if at least one file in this period window is new/modified since last export
            boolean anyUnexported = false;
            for (int i = 0; i < periodFiles.size(); i++) {
                File f = periodFiles.get(i);
                if (!db.isSlideFileAlreadyExported(f.getAbsolutePath(), f.lastModified())) {
                    anyUnexported = true;
                    break;
                }
            }
            if (!anyUnexported && !"Manual".equals(periodLabel)) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                return "Already exported " + resolvedPeriod;
            }

            PdfExporter.ExportResult res = PdfExporter.exportSlideFiles(
                    appCtx, repo, periodFiles, win.periodFolder, win.istDateYmd, resolvedPeriod);
            if (res == null) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                return "No non-blank slides for " + resolvedPeriod;
            }

            db.markSlideFilesExported(res.exportedFiles);

            if (db.hasPendingOrUploadedSha(res.sha256)) {
                DailyFileLogger.logAsync(appCtx, resolvedPeriod, res.file.getName(), "DUPLICATE_PDF_SKIPPED", "");
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                return "Saved " + res.file.getName() + " (already queued/uploaded)";
            }

            String initialStatus = UploadConfig.isBridgeConfigured(appCtx)
                    ? ExportLogDb.STATUS_PENDING
                    : ExportLogDb.STATUS_LOCAL_ONLY;

            db.insertExport(
                    res.file.getName(),
                    res.file.getAbsolutePath(),
                    resolvedPeriod,
                    res.pageCount,
                    res.sha256,
                    initialStatus
            );
            DailyFileLogger.logAsync(appCtx, resolvedPeriod, res.file.getName(), "PDF_CREATED_" + initialStatus, "");

            UploadQueueManager.tryUploadPendingAsync(appCtx);
            return "Saved " + res.file.getName() + " (" + res.pageCount + " pages)";
        } catch (Throwable e) {
            DailyFileLogger.logAsync(appCtx, periodLabel, "-", "EXPORT_ERROR", e.getClass().getSimpleName());
            return "Export failed: " + e.getMessage();
        } finally {
            BUSY.set(false);
        }
    }

    private static int sweepJunkSlidesBlocking(Context appCtx, SlideRepository repo) {
        int totalPages = 0;
        ExportLogDb db = ExportLogDb.getInstance(appCtx);
        Map<String, List<File>> junkByDate = repo.groupJunkFilesByIstDate(db);
        if (junkByDate.isEmpty()) return 0;

        for (Map.Entry<String, List<File>> entry : junkByDate.entrySet()) {
            String ymd = entry.getKey();
            List<File> files = entry.getValue();
            if (files == null || files.isEmpty()) continue;
            try {
                PdfExporter.ExportResult res = PdfExporter.exportSlideFiles(
                        appCtx, repo, files, PeriodSchedule.FOLDER_JUNK, ymd, PeriodSchedule.LABEL_JUNK);
                if (res != null) {
                    db.markSlideFilesExported(res.exportedFiles);
                    db.insertExport(
                            res.file.getName(),
                            res.file.getAbsolutePath(),
                            PeriodSchedule.LABEL_JUNK,
                            res.pageCount,
                            res.sha256,
                            ExportLogDb.STATUS_JUNK_LOCAL_ONLY
                    );
                    DailyFileLogger.logAsync(appCtx, PeriodSchedule.LABEL_JUNK, res.file.getName(), "JUNK_LOCAL_SAVED", "");
                    totalPages += res.pageCount;
                }
            } catch (Throwable ignored) {
            }
        }
        return totalPages;
    }
}
