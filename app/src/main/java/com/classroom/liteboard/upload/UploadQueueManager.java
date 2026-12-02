package com.classroom.liteboard.upload;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.util.Base64;
import com.classroom.liteboard.storage.ExportLogDb;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline-aware, OOM-guarded background uploader.
 * - Regular period PDFs stay in /sdcard/SensesNotes/Outbox/ and auto-upload if a bridge is set.
 * - otherTeacherJunk PDFs are marked JUNK_LOCAL_ONLY and never uploaded to students' Drive.
 */
public final class UploadQueueManager {
    private static final int MAX_RETRIES = 8;
    private static final long MAX_UPLOAD_BYTES = 12L * 1024L * 1024L; // 12 MB RAM guard
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final ExecutorService UPLOAD_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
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

    public static void processPendingBlocking(Context appCtx) {
        if (!UploadConfig.isBridgeConfigured(appCtx) || !isOnline(appCtx)) {
            return;
        }
        String webhookUrl = UploadConfig.getWebhookUrl(appCtx);
        String token = UploadConfig.getBridgeToken(appCtx);
        ExportLogDb db = ExportLogDb.getInstance(appCtx);
        List<ExportLogDb.LogEntry> pending = db.getPendingUploads(MAX_RETRIES);

        for (int i = 0; i < pending.size(); i++) {
            if (!isOnline(appCtx)) {
                break;
            }
            ExportLogDb.LogEntry item = pending.get(i);
            File file = new File(item.localPath);
            if (!file.exists()) {
                db.markFailed(item.id, MAX_RETRIES, "Local PDF missing");
                continue;
            }
            if (file.length() > MAX_UPLOAD_BYTES) {
                db.markFailed(item.id, MAX_RETRIES, "File exceeds 12 MB RAM upload guard");
                continue;
            }
            if (db.isDuplicateSha(item.sha256)) {
                db.markUploaded(item.id);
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
                } else {
                    db.markFailed(item.id, item.retryCount + 1, "HTTP " + code);
                }
            } catch (Throwable e) {
                db.markFailed(item.id, item.retryCount + 1, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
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
