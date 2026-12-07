package com.classroom.liteboard.upload;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.util.Base64;
import com.classroom.liteboard.storage.ExportLogDb;
import com.classroom.liteboard.util.DailyFileLogger;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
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

public final class UploadQueueManager {
    private static final int MAX_RETRIES = 12;
    private static final long MAX_UPLOAD_BYTES = 20L * 1024L * 1024L;
    private static final long[] BACKOFF_SECONDS = {30L, 60L, 120L, 240L, 480L, 600L};
    private static final int RAW_CHUNK_SIZE = 12288;

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile ScheduledFuture<?> pendingBackoffTask;

    private static final ScheduledExecutorService UPLOAD_EXEC = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "LiteBoard-Upload");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        }
    });

    private UploadQueueManager() {}

    @SuppressWarnings("deprecation")
    public static boolean isOnline(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        return true;
                    }
                }
            }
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
        if (!UploadConfig.isBridgeConfigured(appCtx) || !isOnline(appCtx)) return;
        String webhookUrl = UploadConfig.getWebhookUrl(appCtx);
        String token = UploadConfig.getBridgeToken(appCtx);
        ExportLogDb db = ExportLogDb.getInstance(appCtx);
        List<ExportLogDb.LogEntry> pending = db.getPendingUploads(MAX_RETRIES);
        int highestFailureRetry = -1;

        for (ExportLogDb.LogEntry item : pending) {
            if (!isOnline(appCtx)) {
                DailyFileLogger.logAsync(appCtx, "Queue", "-", "DEFERRED", "NetworkDisconnected");
                break;
            }
            File file = new File(item.localPath);
            if (!file.exists()) {
                db.markFailed(item.id, MAX_RETRIES, "Local PDF missing");
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAILED", "MissingFile");
                continue;
            }
            if (file.length() > MAX_UPLOAD_BYTES) {
                db.markFailed(item.id, MAX_RETRIES, "Exceeds 20 MB upload cap");
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "UPLOAD_FAILED", "FileTooLarge");
                continue;
            }
            if (db.isUploadedSha(item.sha256)) {
                db.markUploaded(item.id);
                DailyFileLogger.logAsync(appCtx, item.periodLabel, item.filename, "DEDUP_SKIPPED", "");
                continue;
            }

            HttpURLConnection conn = null;
            try {
                String headerStr = "token=" + URLEncoder.encode(token, "UTF-8")
                        + "&filename=" + URLEncoder.encode(item.filename, "UTF-8")
                        + "&sha256=" + URLEncoder.encode(item.sha256, "UTF-8")
                        + "&data=";
                byte[] headerBytes = headerStr.getBytes(StandardCharsets.UTF_8);
                long dataEncodedLen = measureUrlEncodedBase64Length(file);
                long totalLength = headerBytes.length + dataEncodedLen;

                URL url = new URL(webhookUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(45000);
                conn.setInstanceFollowRedirects(true);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                conn.setFixedLengthStreamingMode(totalLength);

                try (OutputStream os = new BufferedOutputStream(conn.getOutputStream(), 16384)) {
                    os.write(headerBytes);
                    streamUrlEncodedBase64(file, os);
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
                if (conn != null) conn.disconnect();
            }
        }

        if (highestFailureRetry > 0 && highestFailureRetry < MAX_RETRIES && isOnline(appCtx)) {
            int idx = Math.min(BACKOFF_SECONDS.length - 1, highestFailureRetry - 1);
            scheduleBackoffRetry(appCtx, BACKOFF_SECONDS[idx]);
        }
    }

    private static long measureUrlEncodedBase64Length(File file) throws IOException {
        byte[] raw = new byte[RAW_CHUNK_SIZE];
        long total = 0L;
        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(file), RAW_CHUNK_SIZE)) {
            int n;
            while ((n = readFullyChunk(bis, raw)) > 0) {
                byte[] b64 = Base64.encode(raw, 0, n, Base64.NO_WRAP);
                for (byte c : b64) total += (c == '+' || c == '/' || c == '=') ? 3L : 1L;
            }
        }
        return total;
    }

    private static void streamUrlEncodedBase64(File file, OutputStream out) throws IOException {
        byte[] raw = new byte[RAW_CHUNK_SIZE];
        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(file), RAW_CHUNK_SIZE)) {
            int n;
            while ((n = readFullyChunk(bis, raw)) > 0) {
                byte[] b64 = Base64.encode(raw, 0, n, Base64.NO_WRAP);
                for (byte c : b64) {
                    if (c == '+') { out.write('%'); out.write('2'); out.write('B'); }
                    else if (c == '/') { out.write('%'); out.write('2'); out.write('F'); }
                    else if (c == '=') { out.write('%'); out.write('3'); out.write('D'); }
                    else { out.write(c); }
                }
            }
        }
    }

    private static int readFullyChunk(BufferedInputStream bis, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int r = bis.read(buf, total, buf.length - total);
            if (r < 0) break;
            total += r;
        }
        return total;
    }

    private static void scheduleBackoffRetry(final Context appCtx, long delaySec) {
        cancelScheduledBackoff();
        try {
            pendingBackoffTask = UPLOAD_EXEC.schedule(new Runnable() {
                @Override public void run() { tryUploadPendingAsync(appCtx); }
            }, delaySec, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    private static void cancelScheduledBackoff() {
        ScheduledFuture<?> f = pendingBackoffTask;
        if (f != null) {
            f.cancel(false);
            pendingBackoffTask = null;
        }
    }
}
