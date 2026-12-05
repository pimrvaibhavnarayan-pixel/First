package com.classroom.liteboard.storage;

import android.content.Context;
import android.os.Environment;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import com.classroom.liteboard.schedule.PeriodSchedule;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Period-folder native slide persistence (.slb) with atomic writes (.tmp -> rename).
 *
 * Key rules implemented:
 * - Fixed period folders under /sdcard/SensesNotes/Periods/:
 *     Period1/, Period2/, Period3/, Period4/, Period5/, OtherTeacherJunk/
 *   (no new folder created each day; every day's notes for a period live in that period folder).
 * - New slide periodic/final save: writes a new timestamped .slb filename and replaces the
 *   previous timestamped .slb file for that same slide.
 * - Editing an earlier (finalized) slide: overwrites the exact same filename and retains the
 *   original timestamp without renaming.
 * - Trash / Clear protection: saveDeletedSnapshot() saves the non-empty slide as
 *   deleted_<timestamp>_<slideId>.slb without creating empty files, and PDF export includes it.
 */
public final class SlideRepository {
    private static final int MAGIC = 0x534C4232; // "SLB2" (also reads legacy SLB1)
    private static final int MAGIC_V1 = 0x534C4231;
    private static final int FORMAT_VERSION = 2;

    private static volatile SlideRepository instance;

    private final Context appContext;
    private final File internalMetaDir;
    private final File indexFile;
    private final Object lock = new Object();
    private final Map<String, SlideMeta> metaMap = new LinkedHashMap<>();
    private final ExecutorService ioExecutor;

    public static final class SlideMeta {
        public final String slideId;
        public int pageNumber;
        public int backgroundColor;
        public boolean gridEnabled;
        public long createdAtMs;
        public long updatedAtMs;
        public long exportedAtMs;
        public boolean hasInk;
        public String periodFolder;
        public String savedFileName;
        public boolean isFinalized;

        public SlideMeta(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                         long createdAtMs, long updatedAtMs, long exportedAtMs, boolean hasInk,
                         String periodFolder, String savedFileName, boolean isFinalized) {
            this.slideId = slideId;
            this.pageNumber = pageNumber;
            this.backgroundColor = backgroundColor;
            this.gridEnabled = gridEnabled;
            this.createdAtMs = createdAtMs;
            this.updatedAtMs = updatedAtMs;
            this.exportedAtMs = exportedAtMs;
            this.hasInk = hasInk;
            this.periodFolder = periodFolder != null && !periodFolder.isEmpty() ? periodFolder : PeriodSchedule.FOLDER_JUNK;
            this.savedFileName = savedFileName != null ? savedFileName : "";
            this.isFinalized = isFinalized;
        }
    }

    public static SlideRepository getInstance(Context context) {
        if (instance == null) {
            synchronized (SlideRepository.class) {
                if (instance == null) {
                    instance = new SlideRepository(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private SlideRepository(Context appContext) {
        this.appContext = appContext;
        this.internalMetaDir = new File(appContext.getFilesDir(), "slides_v2");
        if (!internalMetaDir.exists()) {
            internalMetaDir.mkdirs();
        }
        this.indexFile = new File(internalMetaDir, "index.tsv");
        this.ioExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "LiteBoard-SlideIO");
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            }
        });
        ensurePeriodFoldersExist();
        loadIndex();
    }

    public File resolvePeriodsRootDir() {
        File pub = new File(Environment.getExternalStorageDirectory(), "SensesNotes/Periods");
        if (canWriteDir(pub)) {
            return pub;
        }
        File appDir = new File(appContext.getExternalFilesDir(null), "SensesNotes/Periods");
        if (!appDir.exists()) appDir.mkdirs();
        return appDir;
    }

    public File getPeriodDir(String periodFolder) {
        String safe = (periodFolder == null || periodFolder.isEmpty())
                ? PeriodSchedule.FOLDER_JUNK
                : periodFolder.replaceAll("[^A-Za-z0-9_-]", "");
        File dir = new File(resolvePeriodsRootDir(), safe);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private void ensurePeriodFoldersExist() {
        try {
            for (int i = 0; i < PeriodSchedule.PERIOD_LABELS.length; i++) {
                getPeriodDir(PeriodSchedule.PERIOD_LABELS[i]);
            }
            getPeriodDir(PeriodSchedule.FOLDER_JUNK);
        } catch (Throwable ignored) {
        }
    }

    public void flushPendingIoBlocking() {
        try {
            Future<?> f = ioExecutor.submit(new Runnable() {
                @Override public void run() { /* barrier */ }
            });
            f.get(4, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
    }

    public SlideData createNewSlide(int backgroundColor, boolean gridEnabled) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            int nextPage = metaMap.size() + 1;
            String id = String.format(Locale.US, "s_%04d_%d", nextPage, now);
            String folder = PeriodSchedule.resolvePeriodFolder(appContext, now);
            SlideData slide = new SlideData(id, nextPage, backgroundColor, gridEnabled, folder, now);
            SlideMeta meta = new SlideMeta(id, nextPage, backgroundColor, gridEnabled,
                    now, now, 0L, false, folder, "", false);
            metaMap.put(id, meta);
            persistIndexLocked();
            return slide;
        }
    }

    public List<SlideMeta> listAllMeta() {
        synchronized (lock) {
            List<SlideMeta> list = new ArrayList<>(metaMap.values());
            sortByPage(list);
            return list;
        }
    }

    /**
     * Saves a slide asynchronously.
     * @param replaceTimestampForNewSlide If true and slide is not yet finalized, generates a fresh
     *        timestamped filename and deletes the previous periodic timestamped file for this slide.
     *        If the slide is already finalized (editing an earlier slide), ALWAYS overwrites the
     *        exact same filename and retains its original timestamp.
     */
    public void saveSlideAsync(final SlideData snapshot, final boolean replaceTimestampForNewSlide) {
        if (snapshot == null) return;
        try {
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    saveSlideBlocking(snapshot, replaceTimestampForNewSlide);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public String saveSlideBlocking(SlideData snapshot, boolean replaceTimestampForNewSlide) {
        if (snapshot == null || !snapshot.hasVisibleInk()) {
            // Never create empty .slb files on disk
            return "";
        }
        synchronized (lock) {
            SlideMeta existing = metaMap.get(snapshot.slideId);
            String folder = (existing != null && existing.periodFolder != null && !existing.periodFolder.isEmpty())
                    ? existing.periodFolder
                    : snapshot.periodFolder;
            if (folder == null || folder.isEmpty()) {
                folder = PeriodSchedule.resolvePeriodFolder(appContext, snapshot.updatedAtMs);
            }

            File dir = getPeriodDir(folder);
            String oldFileName = existing != null ? existing.savedFileName : snapshot.savedFileName;
            boolean alreadyFinalized = (existing != null && existing.isFinalized) || snapshot.isFinalized;

            String targetFileName;
            boolean shouldDeleteOld = false;
            if (alreadyFinalized && oldFileName != null && !oldFileName.isEmpty()) {
                // Rule 8.3: Editing an earlier slide overwrites the exact same filename & original timestamp
                targetFileName = oldFileName;
            } else if (!replaceTimestampForNewSlide && oldFileName != null && !oldFileName.isEmpty()) {
                targetFileName = oldFileName;
            } else {
                // Rule 8.2: Periodic save (4.5 min) or final '+' / manual save uses new timestamp & replaces old
                long ts = System.currentTimeMillis();
                targetFileName = PeriodSchedule.formatFileTimestamp(ts) + "_" + snapshot.slideId + ".slb";
                if (oldFileName != null && !oldFileName.isEmpty() && !oldFileName.equals(targetFileName)) {
                    shouldDeleteOld = true;
                }
            }

            File targetFile = new File(dir, targetFileName);
            if (!writeSlideFileAtomic(targetFile, snapshot)) {
                return oldFileName != null ? oldFileName : "";
            }

            if (shouldDeleteOld) {
                File oldFile = new File(dir, oldFileName);
                if (oldFile.exists() && !oldFileName.startsWith("deleted_")) {
                    oldFile.delete();
                }
            }

            long preservedExported = existing != null ? Math.max(existing.exportedAtMs, snapshot.exportedAtMs) : snapshot.exportedAtMs;
            boolean finalFlag = alreadyFinalized || snapshot.isFinalized;
            SlideMeta updated = new SlideMeta(
                    snapshot.slideId,
                    snapshot.pageNumber,
                    snapshot.backgroundColor,
                    snapshot.gridEnabled,
                    snapshot.createdAtMs,
                    snapshot.updatedAtMs,
                    preservedExported,
                    true,
                    folder,
                    targetFileName,
                    finalFlag
            );
            metaMap.put(snapshot.slideId, updated);
            snapshot.savedFileName = targetFileName;
            snapshot.periodFolder = folder;
            snapshot.isFinalized = finalFlag;
            persistIndexLocked();
            return targetFileName;
        }
    }

    /**
     * Careful Trash/Clear handler:
     * - Never deletes or overwrites an existing saved slide with an empty file.
     * - Saves the non-empty slide into its period folder as deleted_<timestamp>_<slideId>.slb.
     * - Removes any non-deleted duplicate for that exact slideId so the PDF won't duplicate it,
     *   while guaranteeing the deleted slide is preserved AND bundled into the period PDF.
     */
    public void saveDeletedSnapshotAsync(final SlideData snapshot) {
        if (snapshot == null || !snapshot.hasVisibleInk()) return;
        try {
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    saveDeletedSnapshotBlocking(snapshot);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public String saveDeletedSnapshotBlocking(SlideData snapshot) {
        if (snapshot == null || !snapshot.hasVisibleInk()) {
            return "";
        }
        synchronized (lock) {
            SlideMeta existing = metaMap.get(snapshot.slideId);
            String folder = (existing != null && existing.periodFolder != null && !existing.periodFolder.isEmpty())
                    ? existing.periodFolder
                    : snapshot.periodFolder;
            if (folder == null || folder.isEmpty()) {
                folder = PeriodSchedule.resolvePeriodFolder(appContext, System.currentTimeMillis());
            }
            File dir = getPeriodDir(folder);
            String oldFileName = existing != null ? existing.savedFileName : snapshot.savedFileName;
            long ts = System.currentTimeMillis();
            String deletedName = "deleted_" + PeriodSchedule.formatFileTimestamp(ts) + "_" + snapshot.slideId + ".slb";

            File targetFile = new File(dir, deletedName);
            if (!writeSlideFileAtomic(targetFile, snapshot)) {
                return "";
            }

            // If a non-deleted copy existed for this exact slide before clearing, replace it with the deleted_ copy
            // so the period folder keeps the full content without duplicating the same slide twice in the PDF.
            if (oldFileName != null && !oldFileName.isEmpty() && !oldFileName.startsWith("deleted_")) {
                File oldFile = new File(dir, oldFileName);
                if (oldFile.exists()) {
                    oldFile.delete();
                }
            }

            // Detach the cleared slideId from the deleted file so any NEW notes written on the cleared canvas
            // will save to a brand-new file instead of overwriting deleted_*.slb!
            if (existing != null) {
                existing.savedFileName = "";
                existing.isFinalized = false;
                existing.hasInk = false;
                persistIndexLocked();
            }
            return deletedName;
        }
    }

    public SlideData loadSlide(String slideId) {
        if (slideId == null) return null;
        synchronized (lock) {
            SlideMeta meta = metaMap.get(slideId);
            if (meta == null) return null;
            if (meta.savedFileName == null || meta.savedFileName.isEmpty()) {
                return fallbackEmptySlide(meta);
            }
            File file = new File(getPeriodDir(meta.periodFolder), meta.savedFileName);
            if (!file.exists()) {
                return fallbackEmptySlide(meta);
            }
            SlideData loaded = readSlideFile(file, meta.slideId, meta.periodFolder, meta.savedFileName, meta.isFinalized);
            if (loaded != null) {
                loaded.exportedAtMs = Math.max(loaded.exportedAtMs, meta.exportedAtMs);
                return loaded;
            }
            return fallbackEmptySlide(meta);
        }
    }

    /**
     * Source-of-truth period folder scan for PDF bundling (Section 8.5):
     * Reads all .slb files (including deleted_*.slb) in the specified period folder whose
     * file timestamp falls within [windowStartMs, windowEndMs], ordered chronologically/by page.
     */
    public List<File> listPeriodFolderFilesForWindow(String periodFolder, long windowStartMs, long windowEndMs) {
        synchronized (lock) {
            File dir = getPeriodDir(periodFolder);
            File[] raw = dir.listFiles();
            List<File> matches = new ArrayList<>();
            if (raw == null) return matches;

            for (int i = 0; i < raw.length; i++) {
                File f = raw[i];
                if (!f.isFile() || !f.getName().endsWith(".slb")) continue;
                long fileTs = parseTimestampFromFilename(f.getName(), f.lastModified());
                if (fileTs >= windowStartMs && fileTs <= windowEndMs) {
                    matches.add(f);
                }
            }
            Collections.sort(matches, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    long ta = parseTimestampFromFilename(a.getName(), a.lastModified());
                    long tb = parseTimestampFromFilename(b.getName(), b.lastModified());
                    int c = Long.compare(ta, tb);
                    return c != 0 ? c : a.getName().compareTo(b.getName());
                }
            });
            return matches;
        }
    }

    /**
     * Groups unexported junk .slb files in OtherTeacherJunk/ by their IST date (YYYY-MM-DD).
     */
    public Map<String, List<File>> groupJunkFilesByIstDate(ExportLogDb exportedTracker) {
        synchronized (lock) {
            Map<String, List<File>> grouped = new TreeMap<>();
            File dir = getPeriodDir(PeriodSchedule.FOLDER_JUNK);
            File[] raw = dir.listFiles();
            if (raw == null) return grouped;

            for (int i = 0; i < raw.length; i++) {
                File f = raw[i];
                if (!f.isFile() || !f.getName().endsWith(".slb")) continue;
                long fileTs = parseTimestampFromFilename(f.getName(), f.lastModified());
                String ymd = PeriodSchedule.formatIstDate(fileTs);
                if (exportedTracker != null && exportedTracker.isSlideFileAlreadyExported(f.getAbsolutePath(), f.lastModified())) {
                    continue;
                }
                List<File> list = grouped.get(ymd);
                if (list == null) {
                    list = new ArrayList<>();
                    grouped.put(ymd, list);
                }
                list.add(f);
            }
            for (List<File> list : grouped.values()) {
                Collections.sort(list, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        long ta = parseTimestampFromFilename(a.getName(), a.lastModified());
                        long tb = parseTimestampFromFilename(b.getName(), b.lastModified());
                        return Long.compare(ta, tb);
                    }
                });
            }
            return grouped;
        }
    }

    public SlideData readSlideFile(File file, String fallbackId, String periodFolder,
                                   String fileName, boolean isFinalized) {
        if (file == null || !file.exists()) return null;
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 16384))) {
            int magic = dis.readInt();
            int ver = dis.readInt();
            if ((magic != MAGIC && magic != MAGIC_V1) || (ver != FORMAT_VERSION && ver != 1)) {
                return null;
            }
            int pageNum = dis.readInt();
            int bg = dis.readInt();
            boolean grid = dis.readBoolean();
            long created = dis.readLong();
            long updated = dis.readLong();
            long exported = dis.readLong();
            int strokeCount = dis.readInt();
            if (strokeCount < 0 || strokeCount > SlideData.MAX_STROKES_PER_SLIDE) {
                return null;
            }
            SlideData slide = new SlideData(fallbackId, pageNum, bg, grid, periodFolder, created);
            slide.updatedAtMs = updated;
            slide.exportedAtMs = exported;
            slide.savedFileName = fileName;
            slide.isFinalized = isFinalized;

            for (int i = 0; i < strokeCount; i++) {
                int color = dis.readInt();
                float width = dis.readFloat();
                int type = dis.readInt();
                int ptCount = dis.readInt();
                if (ptCount < 0 || ptCount > Stroke.MAX_POINTS_PER_STROKE) {
                    break;
                }
                Stroke s = new Stroke(color, width, type, Math.max(1, ptCount));
                for (int j = 0; j < ptCount; j++) {
                    float x = dis.readFloat();
                    float y = dis.readFloat();
                    s.forceAddPoint(x, y);
                }
                if (s.count > 0 && type != 2) { // ignore legacy TYPE_AREA_ERASER if any
                    slide.strokes.add(s);
                }
            }
            slide.userStrokeCounter = slide.strokes.size();
            return slide;
        } catch (Throwable e) {
            return null;
        }
    }

    private boolean writeSlideFileAtomic(File target, SlideData snapshot) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 16384))) {
            dos.writeInt(MAGIC);
            dos.writeInt(FORMAT_VERSION);
            dos.writeInt(snapshot.pageNumber);
            dos.writeInt(snapshot.backgroundColor);
            dos.writeBoolean(snapshot.gridEnabled);
            dos.writeLong(snapshot.createdAtMs);
            dos.writeLong(snapshot.updatedAtMs);
            dos.writeLong(snapshot.exportedAtMs);
            int strokeCount = Math.min(snapshot.strokes.size(), SlideData.MAX_STROKES_PER_SLIDE);
            dos.writeInt(strokeCount);
            for (int i = 0; i < strokeCount; i++) {
                Stroke s = snapshot.strokes.get(i);
                dos.writeInt(s.color);
                dos.writeFloat(s.width);
                dos.writeInt(s.type);
                int ptCount = Math.min(s.count, Stroke.MAX_POINTS_PER_STROKE);
                dos.writeInt(ptCount);
                for (int j = 0; j < ptCount; j++) {
                    dos.writeFloat(s.xs[j]);
                    dos.writeFloat(s.ys[j]);
                }
            }
            dos.flush();
        } catch (Throwable e) {
            tmp.delete();
            return false;
        }
        if (target.exists()) {
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return false;
        }
        return true;
    }

    /**
     * Parses yyyyMMdd_HHmmss_SSS from "[deleted_]yyyyMMdd_HHmmss_SSS_s_0001.slb" in IST.
     */
    public static long parseTimestampFromFilename(String name, long fallbackMs) {
        if (name == null) return fallbackMs;
        String clean = name.startsWith("deleted_") ? name.substring(8) : name;
        if (clean.length() < 19) return fallbackMs;
        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US);
            sdf.setTimeZone(PeriodSchedule.IST);
            java.util.Date d = sdf.parse(clean.substring(0, 19));
            return d != null ? d.getTime() : fallbackMs;
        } catch (Throwable e) {
            return fallbackMs;
        }
    }

    private static SlideData fallbackEmptySlide(SlideMeta meta) {
        if (meta == null) return null;
        SlideData empty = new SlideData(meta.slideId, meta.pageNumber, meta.backgroundColor,
                meta.gridEnabled, meta.periodFolder, meta.createdAtMs);
        empty.updatedAtMs = meta.updatedAtMs;
        empty.exportedAtMs = meta.exportedAtMs;
        empty.savedFileName = meta.savedFileName;
        empty.isFinalized = meta.isFinalized;
        return empty;
    }

    private static void sortByPage(List<SlideMeta> list) {
        Collections.sort(list, new Comparator<SlideMeta>() {
            @Override
            public int compare(SlideMeta a, SlideMeta b) {
                int c = Integer.compare(a.pageNumber, b.pageNumber);
                return c != 0 ? c : Long.compare(a.createdAtMs, b.createdAtMs);
            }
        });
    }

    private void loadIndex() {
        synchronized (lock) {
            metaMap.clear();
            if (!indexFile.exists()) return;
            try (BufferedReader br = new BufferedReader(new FileReader(indexFile))) {
                String line;
                while ((line = br.readLine()) != null) {
                    try {
                        String[] p = line.split("\t", -1);
                        if (p.length < 11) continue;
                        SlideMeta m = new SlideMeta(
                                p[0],
                                Integer.parseInt(p[1]),
                                Integer.parseInt(p[2]),
                                "1".equals(p[3]),
                                Long.parseLong(p[4]),
                                Long.parseLong(p[5]),
                                Long.parseLong(p[6]),
                                "1".equals(p[7]),
                                p[8],
                                p[9],
                                "1".equals(p[10])
                        );
                        metaMap.put(m.slideId, m);
                    } catch (Throwable ignoredLine) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void persistIndexLocked() {
        File tmp = new File(internalMetaDir, "index.tsv.tmp");
        try (BufferedWriter bw = new BufferedWriter(new FileWriter(tmp))) {
            for (SlideMeta m : metaMap.values()) {
                bw.write(m.slideId); bw.write('	');
                bw.write(Integer.toString(m.pageNumber)); bw.write('	');
                bw.write(Integer.toString(m.backgroundColor)); bw.write('	');
                bw.write(m.gridEnabled ? "1" : "0"); bw.write('	');
                bw.write(Long.toString(m.createdAtMs)); bw.write('	');
                bw.write(Long.toString(m.updatedAtMs)); bw.write('	');
                bw.write(Long.toString(m.exportedAtMs)); bw.write('	');
                bw.write(m.hasInk ? "1" : "0"); bw.write('	');
                bw.write(m.periodFolder != null ? m.periodFolder : ""); bw.write('	');
                bw.write(m.savedFileName != null ? m.savedFileName : ""); bw.write('	');
                bw.write(m.isFinalized ? "1" : "0");
                bw.newLine();
            }
            bw.flush();
        } catch (IOException e) {
            tmp.delete();
            return;
        }
        if (indexFile.exists()) {
            indexFile.delete();
        }
        tmp.renameTo(indexFile);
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
