package com.classroom.liteboard.export;

import android.content.Context;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.schedule.PeriodSchedule;
import com.classroom.liteboard.storage.ExportLogDb;
import com.classroom.liteboard.storage.SlideRepository;
import com.classroom.liteboard.upload.UploadConfig;
import com.classroom.liteboard.upload.UploadQueueManager;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe, zero-freeze background PDF export coordinator.
 * - Guarantees all '+' async slide saves are flushed before exporting.
 * - Strictly isolates slides written after 3:10 PM IST (or on weekends / prior days) into
 *   {date}_otherTeacherJunk.pdf so Period 1-5 PDFs stay 100% pure.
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

            // 1. Wait for any queued '+' slide writes and silently snapshot the active slide
            repo.flushPendingIoBlocking();
            SlideData liveSnapshot = safeSnapshotLiveSlide();
            if (liveSnapshot != null) {
                repo.saveSlideBlocking(liveSnapshot);
            }

            long nowMs = System.currentTimeMillis();
            String todayIst = PeriodSchedule.formatIstDate(nowMs);

            // 2. Always isolate prior-day, weekend, or after-3:10 PM slides into {date}_otherTeacherJunk.pdf first
            int junkExportedCount = sweepJunkSlidesBlocking(appCtx, repo);

            // If this trigger IS the after-hours junk slot (or manual export after 3:10 PM / weekend), we're done
            boolean isJunkTrigger = PeriodSchedule.LABEL_JUNK.equals(periodLabel)
                    || ("Manual".equals(periodLabel) && PeriodSchedule.isAfterHoursOrWeekend(nowMs));
            if (isJunkTrigger) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                if (junkExportedCount > 0) {
                    return "Saved " + todayIst + "_" + PeriodSchedule.LABEL_JUNK + ".pdf (" + junkExportedCount + " pages)";
                }
                return "No after-hours slides to export";
            }

            // 3. Export strictly today's regular-period chunk (Period1..Period5)
            List<SlideRepository.SlideMeta> regularSlides = repo.listPendingRegularSlidesForDate(todayIst);
            if (regularSlides.isEmpty()) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                if (junkExportedCount > 0) {
                    return "Saved prior after-hours slides as otherTeacherJunk (" + junkExportedCount + "p)";
                }
                return "No new non-blank slides for " + periodLabel;
            }

            PdfExporter.ExportResult res = PdfExporter.exportSlideList(appCtx, repo, regularSlides, todayIst, periodLabel);
            if (res == null) {
                UploadQueueManager.tryUploadPendingAsync(appCtx);
                return "No new non-blank slides for " + periodLabel;
            }

            repo.markSlidesExported(res.exportedSlideIds, System.currentTimeMillis());

            String initialStatus = UploadConfig.isBridgeConfigured(appCtx)
                    ? ExportLogDb.STATUS_PENDING
                    : ExportLogDb.STATUS_LOCAL_ONLY;

            ExportLogDb.getInstance(appCtx).insertExport(
                    res.file.getName(),
                    res.file.getAbsolutePath(),
                    periodLabel,
                    res.pageCount,
                    res.sha256,
                    initialStatus
            );

            UploadQueueManager.tryUploadPendingAsync(appCtx);
            return "Saved " + res.file.getName() + " (" + res.pageCount + " pages)";
        } catch (Throwable e) {
            return "Export failed: " + e.getMessage();
        } finally {
            BUSY.set(false);
        }
    }

    /**
     * Sweeps any unexported slides written after 3:10 PM IST, on weekends, or on earlier dates
     * into {originalDate}_otherTeacherJunk.pdf, tagged JUNK_LOCAL_ONLY so they never contaminate
     * regular period PDFs or upload to students' Drive.
     */
    private static int sweepJunkSlidesBlocking(Context appCtx, SlideRepository repo) {
        int totalPages = 0;
        String todayIst = PeriodSchedule.formatIstDate(System.currentTimeMillis());
        Map<String, List<SlideRepository.SlideMeta>> junkByDate = repo.groupPendingJunkSlidesByIstDate(todayIst);
        if (junkByDate.isEmpty()) {
            return 0;
        }
        ExportLogDb db = ExportLogDb.getInstance(appCtx);
        for (Map.Entry<String, List<SlideRepository.SlideMeta>> entry : junkByDate.entrySet()) {
            String slideDateYmd = entry.getKey();
            List<SlideRepository.SlideMeta> slides = entry.getValue();
            if (slides == null || slides.isEmpty()) continue;
            try {
                PdfExporter.ExportResult res = PdfExporter.exportSlideList(
                        appCtx, repo, slides, slideDateYmd, PeriodSchedule.LABEL_JUNK);
                if (res != null) {
                    repo.markSlidesExported(res.exportedSlideIds, System.currentTimeMillis());
                    db.insertExport(
                            res.file.getName(),
                            res.file.getAbsolutePath(),
                            PeriodSchedule.LABEL_JUNK,
                            res.pageCount,
                            res.sha256,
                            ExportLogDb.STATUS_JUNK_LOCAL_ONLY
                    );
                    totalPages += res.pageCount;
                }
            } catch (Throwable ignored) {
            }
        }
        return totalPages;
    }
}
