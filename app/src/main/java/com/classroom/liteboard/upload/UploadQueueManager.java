package com.classroom.liteboard.upload;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.util.Base64;
import com.classroom.liteboard.storage.ExportLogDb;
import com.classroom.liteboard.util.DailyFileLogger;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android 8.0+ compatible, offline-aware background uploader with exponential backoff.
 * - Uploads ONLY generated PDFs (never native .slb files).
 * - Uses existing Google Apps Script HTTPS POST bridge.
 * - Writes concise operational outcomes to DailyFileLogger (.txt in protected File Manager path).
 */
public final class UploadQueueManager {
    private static final int MAX_RETRIES = 10;
    private static final long MAX_UPLOAD_BYTES = 12L * 1024L * 1024L;
    private static final long[] BACKOFF_SECONDS = {30L, 60L, 120L, 240L, 480L, 600L};

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile ScheduledFuture<?> pendingBackoffTask;

    private static final ScheduledExecutorService UPLOAD_EXEC = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LiteBoard-Upload");
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }
    });

    private UploadQueueManager() {}

    public static boolean isOnline(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable e) {
            return false;
        }
    }

    public static void tryUploadPendingAsync(final Context context) {
        final Context appCtx = context.getApplicationContext();
        if (!UploadConfig.isBridgeConfigured(appCtx)) return;
        if (!isOnline(appCtx)) return;
        if (!RUNNING.compareAndSet(false, true)) return;

        cancelScheduledBackoff();
        try {
            UPLOAD_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        processPendingBlocking(appCtx);
                    } catch (Throwable ignored) {
                    } finally {
                        RUNNING.set(false);
                    }
                }
            });
        } catch (Throwable e) {
            RUNNING.set(false);
        }
    }

    public static void processPendingBlocking(final Context appCtx) {
        if (!UploadConfig.isBridgeConfigured(appCtx) || !isOnline(appCtx)) {
            return;
        }
        String webhookUrl = UploadConfig.getWebhookUrl(appCtx);
        String token = UploadConfig.getBridgeToken(appCtx);
        ExportLogDb db = ExportLogDb.getInstance(appCtx);
        List<ExportLogDb.LogEntry> pending = db.getPendingUploads(MAX_RETRIES);

        int highestFailureRetry = -1;

        for (int i = 0; i < pending.size(); i++) {
            if (!isOnline(appCtx)) {
                DailyFileLogger.logAsync(appCtx, "Queue", "-", "DEFERRED", "NetworkDisconnected");
                break;
            }
            ExportLogDb.LogEntry item = pending.get(i);
            File file = new File(item.localPath);
            if (!file.exists()) {
                db.markFailed(item.id, MAX_RETRIES, "Local PDF missing");
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAILED", "MissingFile");
                continue;
            }
            if (file.length() > MAX_UPLOAD_BYTES) {
                db.markFailed(item.id, MAX_RETRIES, "Exceeds 12 MB RAM guard");
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAILED", "FileTooLarge");
                continue;
            }
            if (db.isDuplicateSha(item.sha256)) {
                db.markUploaded(item.id);
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "DEDUP_SKIPPED", "");
                continue;
            }

            HttpURLConnection conn = null;
            try {
                byte[] pdfBytes = readAllBytes(file);
                String b64 = Base64.encodeToString(pdfBytes, Base64.NO_WRAP);
                String body = "token=" + URLEncoder.encode(token, "UTF-8")
                        + "&filename=" + URLEncoder.encode(item.filename, "UTF-8")
                        + "&sha256=" + URLEncoder.encode(item.sha256, "UTF-8")
                        + "&data=" + URLEncoder.encode(b64, "UTF-8");

                URL url = new URL(webhookUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");

                byte[] postData = body.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(postData);
                    os.flush();
                }

                int code = conn.getResponseCode();
                if (code >= 200 && code < 400) {
                    db.markUploaded(item.id);
                    DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_OK", "");
                } else {
                    int nextRetry = item.retryCount + 1;
                    db.markFailed(item.id, nextRetry, "HTTP " + code);
                    DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAIL", "HTTP_" + code);
                    highestFailureRetry = Math.max(highestFailureRetry, nextRetry);
                }
            } catch (Throwable e) {
                int nextRetry = item.retryCount + 1;
                String errType = e.getClass().getSimpleName();
                db.markFailed(item.id, nextRetry, errType + ": " + e.getMessage());
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAIL", errType);
                highestFailureRetry = Math.max(highestFailureRetry, nextRetry);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        // Schedule exponential backoff retry while app process is alive if any upload failed while online
        if (highestFailureRetry > 0 && highestFailureRetry < MAX_RETRIES && isOnline(appCtx)) {
            int idx = Math.min(BACKOFF_SECONDS.length - 1, highestFailureRetry - 1);
            long delaySec = BACKOFF_SECONDS[idx];
            scheduleBackoffRetry(appCtx, delaySec);
        }
    }

    private static void scheduleBackoffRetry(final Context appCtx, long delaySec) {
        cancelScheduledBackoff();
        try {
            pendingBackoffTask = UPLOAD_EXEC.schedule(new Runnable() {
                @Override
                public void run() {
                    tryUploadPendingAsync(appCtx);
                }
            }, delaySec, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    private static void cancelScheduledBackoff() {
        ScheduledFuture<?> f = pendingBackoffTask;
        if (f != null) {
            f.cancel(false);
            pendingBackoffTask = null;
        }
    }

    private static byte[] readAllBytes(File file) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) file.length());
        byte[] buf = new byte[8192];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }
}
