package com.classroom.liteboard.export;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.pdf.PdfDocument;
import android.os.Environment;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import com.classroom.liteboard.storage.SlideRepository;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Streams one saved vector slide at a time into Android's built-in PdfDocument.
 * - Peak RAM stays minimal (~3-5 MB) and blank slides are stripped automatically.
 * - Uses clean date + period naming:
 *     2026-12-02_Period1.pdf ... 2026-12-02_Period5.pdf
 *     2026-12-02_otherTeacherJunk.pdf (anything written after 3:10 PM IST or on weekends)
 */
public final class PdfExporter {
    public static final float VIRTUAL_W = 1920f;
    public static final float VIRTUAL_H = 1080f;
    private static final int PDF_PAGE_W = 960;
    private static final int PDF_PAGE_H = 540;
    private static final float PDF_SCALE = 0.5f;

    public static final class ExportResult {
        public final File file;
        public final int pageCount;
        public final String sha256;
        public final List<String> exportedSlideIds;

        public ExportResult(File file, int pageCount, String sha256, List<String> exportedSlideIds) {
            this.file = file;
            this.pageCount = pageCount;
            this.sha256 = sha256;
            this.exportedSlideIds = exportedSlideIds;
        }
    }

    public static File resolveOutboxDir(Context context) {
        File publicOutbox = new File(Environment.getExternalStorageDirectory(), "SensesNotes/Outbox");
        if (canWriteDirectory(publicOutbox)) {
            return publicOutbox;
        }
        File appOutbox = new File(context.getExternalFilesDir(null), "SensesNotes/Outbox");
        if (!appOutbox.exists()) {
            appOutbox.mkdirs();
        }
        return appOutbox;
    }

    private static boolean canWriteDirectory(File dir) {
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                return false;
            }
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

    public static ExportResult exportSlideList(Context context, SlideRepository repo,
                                               List<SlideRepository.SlideMeta> candidates,
                                               String istDateYmd, String fileTag) throws IOException {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }

        PdfDocument doc = new PdfDocument();
        List<String> exportedIds = new ArrayList<>();
        Paint bgPaint = new Paint();
        Paint gridPaint = new Paint();
        gridPaint.setColor(0x16FFFFFF);
        gridPaint.setStrokeWidth(1.5f);
        Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        Path reusablePath = new Path();

        int pdfPageNum = 0;
        try {
            for (int i = 0; i < candidates.size(); i++) {
                SlideRepository.SlideMeta meta = candidates.get(i);
                SlideData slide = repo.loadSlide(meta.slideId);
                if (slide == null || !slide.hasVisibleInk()) {
                    continue; // Strictly strip any blank page
                }

                pdfPageNum++;
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(PDF_PAGE_W, PDF_PAGE_H, pdfPageNum).create();
                PdfDocument.Page page = doc.startPage(info);
                Canvas canvas = page.getCanvas();
                canvas.save();
                canvas.scale(PDF_SCALE, PDF_SCALE);

                bgPaint.setColor(slide.backgroundColor);
                canvas.drawRect(0f, 0f, VIRTUAL_W, VIRTUAL_H, bgPaint);

                if (slide.gridEnabled) {
                    float step = 60f;
                    for (float x = step; x < VIRTUAL_W; x += step) {
                        canvas.drawLine(x, 0f, x, VIRTUAL_H, gridPaint);
                    }
                    for (float y = step; y < VIRTUAL_H; y += step) {
                        canvas.drawLine(0f, y, VIRTUAL_W, y, gridPaint);
                    }
                }

                for (int sIdx = 0; sIdx < slide.strokes.size(); sIdx++) {
                    Stroke st = slide.strokes.get(sIdx);
                    if (st == null || st.count == 0) continue;
                    if (st.type == Stroke.TYPE_AREA_ERASER) {
                        strokePaint.setColor(slide.backgroundColor);
                        strokePaint.setAlpha(255);
                    } else if (st.type == Stroke.TYPE_THICK_PEN) {
                        strokePaint.setColor(st.color);
                        strokePaint.setAlpha(215);
                    } else {
                        strokePaint.setColor(st.color);
                        strokePaint.setAlpha(255);
                    }
                    strokePaint.setStrokeWidth(st.width);
                    st.buildPath(reusablePath);
                    canvas.drawPath(reusablePath, strokePaint);
                }

                canvas.restore();
                doc.finishPage(page);
                exportedIds.add(slide.slideId);
            }

            if (pdfPageNum == 0) {
                return null;
            }

            File outbox = resolveOutboxDir(context);
            String safeDate = istDateYmd.replaceAll("[^0-9-]", "");
            String safeTag = fileTag.replaceAll("[^A-Za-z0-9_-]", "");
            String baseName = safeDate + "_" + safeTag;
            File outFile = new File(outbox, baseName + ".pdf");
            int suffix = 2;
            while (outFile.exists()) {
                outFile = new File(outbox, baseName + "_" + suffix + ".pdf");
                suffix++;
            }

            File tmpFile = new File(outbox, outFile.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                doc.writeTo(fos);
                fos.flush();
            } catch (Throwable e) {
                tmpFile.delete();
                throw new IOException("PDF write failed: " + e.getMessage(), e);
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.delete();
                throw new IOException("Failed to finalize PDF file: " + outFile.getAbsolutePath());
            }

            String sha = computeSha256(outFile);
            return new ExportResult(outFile, pdfPageNum, sha, exportedIds);
        } catch (OutOfMemoryError oom) {
            throw new IOException("Low memory during PDF generation", oom);
        } finally {
            try {
                doc.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String computeSha256(File file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (FileInputStream fis = new FileInputStream(file)) {
                int n;
                while ((n = fis.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }
}
