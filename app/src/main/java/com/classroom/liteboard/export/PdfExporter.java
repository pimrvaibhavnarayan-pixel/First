package com.classroom.liteboard.export;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.pdf.PdfDocument;
import android.os.Environment;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import com.classroom.liteboard.schedule.PeriodSchedule;
import com.classroom.liteboard.storage.SlideRepository;
import com.classroom.liteboard.ui.PatternRenderer;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Streams one saved vector .slb slide at a time into Android's PdfDocument.
 * Renders each slide's background color, pattern (PLAIN / RULED / GRAPH / DOT_GRID),
 * and ink strokes in chronological order into /sdcard/SensesNotes/FinalPDFs/<period>_<timestamp>.pdf.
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
        public final List<File> exportedFiles;

        public ExportResult(File file, int pageCount, String sha256, List<File> exportedFiles) {
            this.file = file;
            this.pageCount = pageCount;
            this.sha256 = sha256;
            this.exportedFiles = exportedFiles;
        }
    }

    public static File resolveFinalPdfsDir(Context context) {
        File publicDir = new File(Environment.getExternalStorageDirectory(), "SensesNotes/FinalPDFs");
        if (canWriteDirectory(publicDir)) {
            return publicDir;
        }
        File appDir = new File(context.getExternalFilesDir(null), "SensesNotes/FinalPDFs");
        if (!appDir.exists()) {
            appDir.mkdirs();
        }
        return appDir;
    }

    private static boolean canWriteDirectory(File dir) {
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

    public static ExportResult exportSlideFiles(Context context, SlideRepository repo,
                                                List<File> slideFiles, String subjectFolder,
                                                String periodPrefix) throws IOException {
        if (slideFiles == null || slideFiles.isEmpty()) {
            return null;
        }

        float density = Math.max(1f, context.getResources().getDisplayMetrics().density);
        PdfDocument doc = new PdfDocument();
        List<File> includedFiles = new ArrayList<>();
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
            for (int i = 0; i < slideFiles.size(); i++) {
                File f = slideFiles.get(i);
                SlideData slide = repo.readSlideFile(f, f.getName(), subjectFolder, f.getName(), true);
                if (slide == null || !slide.hasVisibleInk()) {
                    continue;
                }

                pdfPageNum++;
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(PDF_PAGE_W, PDF_PAGE_H, pdfPageNum).create();
                PdfDocument.Page page = doc.startPage(info);
                Canvas canvas = page.getCanvas();
                canvas.save();
                canvas.scale(PDF_SCALE, PDF_SCALE);

                bgPaint.setColor(slide.backgroundColor);
                canvas.drawRect(0f, 0f, VIRTUAL_W, VIRTUAL_H, bgPaint);

                CanvasPattern pat = slide.pattern != null ? slide.pattern : CanvasPattern.PLAIN;
                if (pat != CanvasPattern.PLAIN) {
                    PatternRenderer.drawPattern(canvas, (int) VIRTUAL_W, (int) VIRTUAL_H,
                            density, slide.backgroundColor, pat);
                } else if (slide.gridEnabled) {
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
                    strokePaint.setColor(st.color);
                    strokePaint.setAlpha(st.type == Stroke.TYPE_THICK_PEN ? 215 : 255);
                    strokePaint.setStrokeWidth(st.width);
                    st.buildPath(reusablePath);
                    canvas.drawPath(reusablePath, strokePaint);
                }

                canvas.restore();
                doc.finishPage(page);
                includedFiles.add(f);
            }

            if (pdfPageNum == 0) {
                return null;
            }

            File finalDir = resolveFinalPdfsDir(context);
            String safePeriod = PeriodSchedule.sanitizeFileTag(periodPrefix);
            String pdfCreatedTs = PeriodSchedule.formatPdfCreationTimestamp(System.currentTimeMillis());
            String baseName = safePeriod + "_" + pdfCreatedTs;
            File outFile = new File(finalDir, baseName + ".pdf");
            int suffix = 2;
            while (outFile.exists()) {
                outFile = new File(finalDir, baseName + "_" + suffix + ".pdf");
                suffix++;
            }

            File tmpFile = new File(finalDir, outFile.getName() + ".tmp");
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
            return new ExportResult(outFile, pdfPageNum, sha, includedFiles);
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
