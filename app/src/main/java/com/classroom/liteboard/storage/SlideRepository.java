package com.classroom.liteboard.storage;

import android.content.Context;
import android.os.Environment;
import com.classroom.liteboard.model.CanvasPattern;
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
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Subject-folder native slide persistence (.slb) with atomic writes (.tmp -> rename).
 *
 * LiteBoard_Final_2 updates:
 * - Persists per-slide CanvasPattern (PLAIN, RULED, GRAPH, DOT_GRID) so mixed-pattern slides
 *   render accurately both on-board and in exported PDFs.
 * - Separates active UI session slides (cleared on "Quit Safely" so next launch opens at 1/1
 *   with a single blank PLAIN slide) from persistent period/subject folder files (never deleted
 *   or overwritten on Quit Safely; appended in chronological order for 15-min post-period PDF export).
 */
public final class SlideRepository {
    private static final int MAGIC = 0x534C4233;
    private static final int MAGIC_V2 = 0x534C4232;
    private static final int MAGIC_V1 = 0x534C4231;
    private static final int FORMAT_VERSION = 3;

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
        public CanvasPattern pattern;
        public long createdAtMs;
        public long updatedAtMs;
        public long exportedAtMs;
        public boolean hasInk;
        public String periodFolder;
        public String savedFileName;
        public boolean isFinalized;

        public SlideMeta(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                         CanvasPattern pattern, long createdAtMs, long updatedAtMs, long exportedAtMs,
                         boolean hasInk, String periodFolder, String savedFileName, boolean isFinalized) {
            this.slideId = slideId;
            this.pageNumber = pageNumber;
            this.backgroundColor = backgroundColor;
            this.gridEnabled = gridEnabled;
            this.pattern = pattern != null ? pattern : CanvasPattern.PLAIN;
            this.createdAtMs = createdAtMs;
            this.updatedAtMs = updatedAtMs;
            this.exportedAtMs = exportedAtMs;
            this.hasInk = hasInk;
            this.periodFolder = (periodFolder != null && !periodFolder.isEmpty())
                    ? periodFolder : PeriodSchedule.FOLDER_JUNK;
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
        this.internalMetaDir = new File(appContext.getFilesDir(), "slides_v4");
        if (!internalMetaDir.exists()) {
            internalMetaDir.mkdirs();
        }
        this.indexFile = new File(internalMetaDir, "index.tsv");
        this.ioExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "LiteBoard-SlideIO");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            }
        });
        ensureSubjectFoldersExist();
        loadIndex();
    }

    public File resolveSubjectsRootDir() {
        File pub = new File(Environment.getExternalStorageDirectory(), "SensesNotes/Subjects");
        if (canWriteDir(pub)) {
            return pub;
        }
        File appDir = new File(appContext.getExternalFilesDir(null), "SensesNotes/Subjects");
        if (!appDir.exists()) appDir.mkdirs();
        return appDir;
    }

    public File getSubjectDir(String subjectFolder) {
        String safe = PeriodSchedule.sanitizeFolderName(subjectFolder);
        File dir = new File(resolveSubjectsRootDir(), safe);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public void ensureSubjectFoldersExist() {
        try {
            Set<String> folders = PeriodSchedule.getAllKnownSubjectFolders(appContext);
            for (String f : folders) {
                getSubjectDir(f);
            }
        } catch (Throwable ignored) {
        }
    }

    public void flushPendingIoBlocking(long timeoutMs) {
        try {
            Future<?> f = ioExecutor.submit(new Runnable() {
                @Override public void run() { /* barrier */ }
            });
            f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Clears the active UI session slide list so reopening after "Quit Safely" starts
     * cleanly at 1/1 with a blank PLAIN slide while keeping all persisted .slb files in
     * their period/subject folders intact for chronological PDF bundling.
     */
    public void clearActiveSessionUiState() {
        synchronized (lock) {
            metaMap.clear();
            persistIndexLocked();
        }
    }

    public SlideData createNewSlide(int backgroundColor, boolean gridEnabled, CanvasPattern pattern) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            int nextPage = metaMap.size() + 1;
            String id = String.format(Locale.US, "s_%04d_%d", nextPage, now);
            PeriodSchedule.ResolvedSlot active = PeriodSchedule.resolveActiveSlot(appContext, now);
            String folder = active.isNoSave ? PeriodSchedule.FOLDER_JUNK : active.folderName;
            CanvasPattern safePat = pattern != null ? pattern : CanvasPattern.PLAIN;
            SlideData slide = new SlideData(id, nextPage, backgroundColor, gridEnabled, safePat, folder, now);
            SlideMeta meta = new SlideMeta(id, nextPage, backgroundColor, gridEnabled,
                    safePat, now, now, 0L, false, folder, "", false);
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
            return "";
        }
        synchronized (lock) {
            SlideMeta existing = metaMap.get(snapshot.slideId);
            String oldFolder = existing != null ? existing.periodFolder : snapshot.periodFolder;
            String oldFileName = existing != null ? existing.savedFileName : snapshot.savedFileName;
            boolean alreadyFinalized = (existing != null && existing.isFinalized) || snapshot.isFinalized;

            String targetFolder;
            String targetFileName;
            boolean shouldDeleteOld = false;

            if (alreadyFinalized && oldFileName != null && !oldFileName.isEmpty()) {
                targetFolder = (oldFolder != null && !oldFolder.isEmpty()) ? oldFolder : PeriodSchedule.FOLDER_JUNK;
                targetFileName = oldFileName;
            } else {
                long nowMs = System.currentTimeMillis();
                PeriodSchedule.ResolvedSlot active = PeriodSchedule.resolveActiveSlot(appContext, nowMs);
                if (active.isNoSave) {
                    return oldFileName != null ? oldFileName : "";
                }
                targetFolder = active.folderName;

                boolean oldBelongsToFrozenPastPeriod = false;
                if (oldFileName != null && !oldFileName.isEmpty()) {
                    if (!targetFolder.equals(oldFolder)) {
                        oldBelongsToFrozenPastPeriod = true;
                    } else if (active.slot != null) {
                        long oldTs = parseTimestampFromFilename(oldFileName, 0L);
                        java.util.Calendar cal = java.util.Calendar.getInstance(PeriodSchedule.IST);
                        cal.setTimeInMillis(nowMs);
                        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                        cal.set(java.util.Calendar.MINUTE, 0);
                        cal.set(java.util.Calendar.SECOND, 0);
                        cal.set(java.util.Calendar.MILLISECOND, 0);
                        long slotStartMs = cal.getTimeInMillis() + active.slot.startMin * 60_000L;
                        if (oldTs > 0L && oldTs < slotStartMs) {
                            oldBelongsToFrozenPastPeriod = true;
                        }
                    }
                }

                if (oldBelongsToFrozenPastPeriod) {
                    targetFileName = PeriodSchedule.formatFileTimestamp(nowMs) + "_" + snapshot.slideId + ".slb";
                    shouldDeleteOld = false;
                } else if (!replaceTimestampForNewSlide && oldFileName != null && !oldFileName.isEmpty()) {
                    targetFileName = oldFileName;
                } else {
                    targetFileName = PeriodSchedule.formatFileTimestamp(nowMs) + "_" + snapshot.slideId + ".slb";
                    if (oldFileName != null && !oldFileName.isEmpty() && !oldFileName.equals(targetFileName)) {
                        shouldDeleteOld = true;
                    }
                }
            }

            File dir = getSubjectDir(targetFolder);
            File targetFile = new File(dir, targetFileName);
            if (!writeSlideFileAtomic(targetFile, snapshot)) {
                return oldFileName != null ? oldFileName : "";
            }

            if (shouldDeleteOld && oldFolder != null && !oldFolder.isEmpty()) {
                File oldFile = new File(getSubjectDir(oldFolder), oldFileName);
                if (oldFile.exists() && !oldFileName.startsWith("deleted_")) {
                    oldFile.delete();
                }
            }

            long preservedExported = existing != null
                    ? Math.max(existing.exportedAtMs, snapshot.exportedAtMs)
                    : snapshot.exportedAtMs;
            boolean finalFlag = alreadyFinalized || snapshot.isFinalized;
            CanvasPattern pat = snapshot.pattern != null ? snapshot.pattern : CanvasPattern.PLAIN;

            SlideMeta updated = new SlideMeta(
                    snapshot.slideId,
                    snapshot.pageNumber,
                    snapshot.backgroundColor,
                    snapshot.gridEnabled,
                    pat,
                    snapshot.createdAtMs,
                    snapshot.updatedAtMs,
                    preservedExported,
                    true,
                    targetFolder,
                    targetFileName,
                    finalFlag
            );
            metaMap.put(snapshot.slideId, updated);
            snapshot.savedFileName = targetFileName;
            snapshot.periodFolder = targetFolder;
            snapshot.isFinalized = finalFlag;
            persistIndexLocked();
            return targetFileName;
        }
    }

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
            long nowMs = System.currentTimeMillis();
            PeriodSchedule.ResolvedSlot active = PeriodSchedule.resolveActiveSlot(appContext, nowMs);

            String folder;
            if (existing != null && existing.isFinalized && existing.periodFolder != null && !existing.periodFolder.isEmpty()) {
                folder = existing.periodFolder;
            } else if (active.isNoSave) {
                folder = (existing != null && existing.periodFolder != null && !existing.periodFolder.isEmpty())
                        ? existing.periodFolder : PeriodSchedule.FOLDER_JUNK;
            } else {
                folder = active.folderName;
            }

            File dir = getSubjectDir(folder);
            String oldFileName = existing != null ? existing.savedFileName : snapshot.savedFileName;
            String oldFolder = existing != null ? existing.periodFolder : snapshot.periodFolder;

            long tsForName = nowMs;
            if (oldFileName != null && !oldFileName.isEmpty() && folder.equals(oldFolder)) {
                tsForName = parseTimestampFromFilename(oldFileName, nowMs);
            }
            String deletedName = "deleted_" + PeriodSchedule.formatFileTimestamp(tsForName) + "_" + snapshot.slideId + ".slb";

            File targetFile = new File(dir, deletedName);
            if (!writeSlideFileAtomic(targetFile, snapshot)) {
                return "";
            }

            if (oldFileName != null && !oldFileName.isEmpty() && !oldFileName.startsWith("deleted_") && folder.equals(oldFolder)) {
                File oldFile = new File(dir, oldFileName);
                if (oldFile.exists()) {
                    oldFile.delete();
                }
            }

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
            File file = new File(getSubjectDir(meta.periodFolder), meta.savedFileName);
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

    public List<File> listSubjectFilesForWindow(String subjectFolder, long windowStartMs, long windowEndMs) {
        synchronized (lock) {
            File dir = getSubjectDir(subjectFolder);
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
            sortFilesChronologically(matches);
            return matches;
        }
    }

    public List<File> listUnexportedJunkFiles(ExportLogDb exportedTracker, long maxTimestampMs) {
        synchronized (lock) {
            List<File> out = new ArrayList<>();
            File dir = getSubjectDir(PeriodSchedule.FOLDER_JUNK);
            File[] raw = dir.listFiles();
            if (raw == null) return out;

            for (int i = 0; i < raw.length; i++) {
                File f = raw[i];
                if (!f.isFile() || !f.getName().endsWith(".slb")) continue;
                long fileTs = parseTimestampFromFilename(f.getName(), f.lastModified());
                if (fileTs > maxTimestampMs) continue;
                if (exportedTracker != null && exportedTracker.isSlideFileAlreadyExported(f.getAbsolutePath(), f.lastModified())) {
                    continue;
                }
                out.add(f);
            }
            sortFilesChronologically(out);
            return out;
        }
    }

    public SlideData readSlideFile(File file, String fallbackId, String subjectFolder,
                                   String fileName, boolean isFinalized) {
        if (file == null || !file.exists()) return null;
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 16384))) {
            int magic = dis.readInt();
            int ver = dis.readInt();
            if (magic != MAGIC && magic != MAGIC_V2 && magic != MAGIC_V1) {
                return null;
            }
            int pageNum = dis.readInt();
            int bg = dis.readInt();
            boolean grid = dis.readBoolean();
            CanvasPattern pat = CanvasPattern.PLAIN;
            if (magic == MAGIC || ver >= 3) {
                pat = CanvasPattern.fromCode(dis.readInt());
            }
            long created = dis.readLong();
            long updated = dis.readLong();
            long exported = dis.readLong();
            int strokeCount = dis.readInt();
            if (strokeCount < 0 || strokeCount > SlideData.MAX_STROKES_PER_SLIDE) {
                return null;
            }
            SlideData slide = new SlideData(fallbackId, pageNum, bg, grid, pat, subjectFolder, created);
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
                if (s.count > 0 && type != 2) {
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
            dos.writeInt(snapshot.pattern != null ? snapshot.pattern.code : CanvasPattern.PLAIN.code);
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

    private static void sortFilesChronologically(List<File> files) {
        Collections.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                long ta = parseTimestampFromFilename(a.getName(), a.lastModified());
                long tb = parseTimestampFromFilename(b.getName(), b.lastModified());
                int c = Long.compare(ta, tb);
                return c != 0 ? c : a.getName().compareTo(b.getName());
            }
        });
    }

    private static SlideData fallbackEmptySlide(SlideMeta meta) {
        if (meta == null) return null;
        SlideData empty = new SlideData(meta.slideId, meta.pageNumber, meta.backgroundColor,
                meta.gridEnabled, meta.pattern, meta.periodFolder, meta.createdAtMs);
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
                        CanvasPattern pat = CanvasPattern.PLAIN;
                        int idxOffset = 0;
                        if (p.length >= 12) {
                            pat = CanvasPattern.fromCode(Integer.parseInt(p[4]));
                            idxOffset = 1;
                        }
                        SlideMeta m = new SlideMeta(
                                p[0],
                                Integer.parseInt(p[1]),
                                Integer.parseInt(p[2]),
                                "1".equals(p[3]),
                                pat,
                                Long.parseLong(p[4 + idxOffset]),
                                Long.parseLong(p[5 + idxOffset]),
                                Long.parseLong(p[6 + idxOffset]),
                                "1".equals(p[7 + idxOffset]),
                                p[8 + idxOffset],
                                p[9 + idxOffset],
                                "1".equals(p[10 + idxOffset])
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
                bw.write(m.slideId); bw.write('\t');
                bw.write(Integer.toString(m.pageNumber)); bw.write('\t');
                bw.write(Integer.toString(m.backgroundColor)); bw.write('\t');
                bw.write(m.gridEnabled ? "1" : "0"); bw.write('\t');
                bw.write(Integer.toString(m.pattern != null ? m.pattern.code : CanvasPattern.PLAIN.code)); bw.write('\t');
                bw.write(Long.toString(m.createdAtMs)); bw.write('\t');
                bw.write(Long.toString(m.updatedAtMs)); bw.write('\t');
                bw.write(Long.toString(m.exportedAtMs)); bw.write('\t');
                bw.write(m.hasInk ? "1" : "0"); bw.write('\t');
                bw.write(m.periodFolder != null ? m.periodFolder : ""); bw.write('\t');
                bw.write(m.savedFileName != null ? m.savedFileName : ""); bw.write('\t');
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
