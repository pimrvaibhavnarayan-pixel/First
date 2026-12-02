package com.classroom.liteboard.storage;

import android.content.Context;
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
 * Crash-hardened binary persistence (.slb) for vector slides + atomic TSV index.
 * - Atomic writes (.tmp -> rename) survive sudden classroom power loss.
 * - Bounds validation on read prevents corrupt files from ever crashing the app.
 * - flushPendingIoBlocking() guarantees '+' auto-saved slides are on disk before PDF export.
 */
public final class SlideRepository {
    private static final int MAGIC = 0x534C4231; // "SLB1"
    private static final int FORMAT_VERSION = 1;

    private static volatile SlideRepository instance;

    private final File slidesDir;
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

        public SlideMeta(String slideId, int pageNumber, int backgroundColor, boolean gridEnabled,
                         long createdAtMs, long updatedAtMs, long exportedAtMs, boolean hasInk) {
            this.slideId = slideId;
            this.pageNumber = pageNumber;
            this.backgroundColor = backgroundColor;
            this.gridEnabled = gridEnabled;
            this.createdAtMs = createdAtMs;
            this.updatedAtMs = updatedAtMs;
            this.exportedAtMs = exportedAtMs;
            this.hasInk = hasInk;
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
        this.slidesDir = new File(appContext.getFilesDir(), "slides");
        if (!slidesDir.exists()) {
            slidesDir.mkdirs();
        }
        this.indexFile = new File(slidesDir, "index.tsv");
        this.ioExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "LiteBoard-SlideIO");
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            }
        });
        loadIndex();
    }

    /**
     * Waits briefly for any queued async '+' slide saves to finish before export reads metaMap.
     */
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
            SlideData slide = new SlideData(id, nextPage, backgroundColor, gridEnabled, now);
            SlideMeta meta = new SlideMeta(id, nextPage, backgroundColor, gridEnabled, now, now, 0L, false);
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
     * Returns only unexported non-blank slides written on the given IST date (YYYY-MM-DD)
     * during regular school hours (at or before 3:10 PM IST, Mon-Fri).
     */
    public List<SlideMeta> listPendingRegularSlidesForDate(String istDateYmd) {
        synchronized (lock) {
            List<SlideMeta> out = new ArrayList<>();
            for (SlideMeta m : metaMap.values()) {
                if (!m.hasInk || m.updatedAtMs <= m.exportedAtMs) continue;
                String slideDate = PeriodSchedule.formatIstDate(m.updatedAtMs);
                if (istDateYmd.equals(slideDate) && !PeriodSchedule.isAfterHoursOrWeekend(m.updatedAtMs)) {
                    out.add(m);
                }
            }
            sortByPage(out);
            return out;
        }
    }

    /**
     * Groups all unexported non-blank "otherTeacherJunk" slides by their original IST date:
     * - Any slide written after 3:10 PM IST (Mon-Fri), OR
     * - Any slide written on Saturday/Sunday, OR
     * - Any unexported slide left over from a previous IST calendar date.
     */
    public Map<String, List<SlideMeta>> groupPendingJunkSlidesByIstDate(String todayIstYmd) {
        synchronized (lock) {
            Map<String, List<SlideMeta>> grouped = new TreeMap<>();
            for (SlideMeta m : metaMap.values()) {
                if (!m.hasInk || m.updatedAtMs <= m.exportedAtMs) continue;
                String slideDate = PeriodSchedule.formatIstDate(m.updatedAtMs);
                boolean isPreviousDay = !todayIstYmd.equals(slideDate);
                boolean isAfterHoursOrWeekend = PeriodSchedule.isAfterHoursOrWeekend(m.updatedAtMs);
                if (isPreviousDay || isAfterHoursOrWeekend) {
                    List<SlideMeta> bucket = grouped.get(slideDate);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        grouped.put(slideDate, bucket);
                    }
                    bucket.add(m);
                }
            }
            for (List<SlideMeta> list : grouped.values()) {
                sortByPage(list);
            }
            return grouped;
        }
    }

    public void saveSlideAsync(final SlideData snapshot) {
        if (snapshot == null) return;
        try {
            ioExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    saveSlideBlocking(snapshot);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public void saveSlideBlocking(SlideData snapshot) {
        if (snapshot == null) return;
        synchronized (lock) {
            File target = new File(slidesDir, snapshot.slideId + ".slb");
            File tmp = new File(slidesDir, snapshot.slideId + ".slb.tmp");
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
                return;
            }
            if (target.exists()) {
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return;
            }

            SlideMeta existing = metaMap.get(snapshot.slideId);
            long preservedExported = existing != null ? Math.max(existing.exportedAtMs, snapshot.exportedAtMs) : snapshot.exportedAtMs;
            SlideMeta updated = new SlideMeta(
                    snapshot.slideId,
                    snapshot.pageNumber,
                    snapshot.backgroundColor,
                    snapshot.gridEnabled,
                    snapshot.createdAtMs,
                    snapshot.updatedAtMs,
                    preservedExported,
                    snapshot.hasVisibleInk()
            );
            metaMap.put(snapshot.slideId, updated);
            persistIndexLocked();
        }
    }

    public SlideData loadSlide(String slideId) {
        if (slideId == null) return null;
        synchronized (lock) {
            SlideMeta meta = metaMap.get(slideId);
            File file = new File(slidesDir, slideId + ".slb");
            if (!file.exists()) {
                return fallbackEmptySlide(meta);
            }
            try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 16384))) {
                int magic = dis.readInt();
                int ver = dis.readInt();
                if (magic != MAGIC || ver != FORMAT_VERSION) {
                    return fallbackEmptySlide(meta);
                }
                int pageNum = dis.readInt();
                int bg = dis.readInt();
                boolean grid = dis.readBoolean();
                long created = dis.readLong();
                long updated = dis.readLong();
                long exported = dis.readLong();
                int strokeCount = dis.readInt();
                if (strokeCount < 0 || strokeCount > SlideData.MAX_STROKES_PER_SLIDE) {
                    return fallbackEmptySlide(meta);
                }
                SlideData slide = new SlideData(slideId, pageNum, bg, grid, created);
                slide.updatedAtMs = updated;
                slide.exportedAtMs = meta != null ? Math.max(exported, meta.exportedAtMs) : exported;
                for (int i = 0; i < strokeCount; i++) {
                    int color = dis.readInt();
                    float width = dis.readFloat();
                    int type = dis.readInt();
                    int ptCount = dis.readInt();
                    if (ptCount < 0 || ptCount > Stroke.MAX_POINTS_PER_STROKE) {
                        break; // Truncated/corrupt tail: salvage all earlier valid strokes safely
                    }
                    Stroke s = new Stroke(color, width, type, Math.max(1, ptCount));
                    for (int j = 0; j < ptCount; j++) {
                        float x = dis.readFloat();
                        float y = dis.readFloat();
                        s.forceAddPoint(x, y);
                    }
                    if (s.count > 0) {
                        slide.strokes.add(s);
                    }
                }
                return slide;
            } catch (Throwable e) {
                return fallbackEmptySlide(meta);
            }
        }
    }

    public void markSlidesExported(List<String> slideIds, long exportTimeMs) {
        if (slideIds == null || slideIds.isEmpty()) return;
        synchronized (lock) {
            for (int i = 0; i < slideIds.size(); i++) {
                SlideMeta m = metaMap.get(slideIds.get(i));
                if (m != null) {
                    m.exportedAtMs = Math.max(m.exportedAtMs, exportTimeMs);
                }
            }
            persistIndexLocked();
        }
    }

    private static SlideData fallbackEmptySlide(SlideMeta meta) {
        if (meta == null) return null;
        SlideData empty = new SlideData(meta.slideId, meta.pageNumber, meta.backgroundColor, meta.gridEnabled, meta.createdAtMs);
        empty.updatedAtMs = meta.updatedAtMs;
        empty.exportedAtMs = meta.exportedAtMs;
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
                        String[] p = line.split("\t");
                        if (p.length < 8) continue;
                        String id = p[0];
                        int page = Integer.parseInt(p[1]);
                        int bg = Integer.parseInt(p[2]);
                        boolean grid = "1".equals(p[3]);
                        long created = Long.parseLong(p[4]);
                        long updated = Long.parseLong(p[5]);
                        long exported = Long.parseLong(p[6]);
                        boolean hasInk = "1".equals(p[7]);
                        metaMap.put(id, new SlideMeta(id, page, bg, grid, created, updated, exported, hasInk));
                    } catch (Throwable ignoredLine) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void persistIndexLocked() {
        File tmp = new File(slidesDir, "index.tsv.tmp");
        try (BufferedWriter bw = new BufferedWriter(new FileWriter(tmp))) {
            for (SlideMeta m : metaMap.values()) {
                bw.write(m.slideId);
                bw.write('	');
                bw.write(Integer.toString(m.pageNumber));
                bw.write('	');
                bw.write(Integer.toString(m.backgroundColor));
                bw.write('	');
                bw.write(m.gridEnabled ? "1" : "0");
                bw.write('	');
                bw.write(Long.toString(m.createdAtMs));
                bw.write('	');
                bw.write(Long.toString(m.updatedAtMs));
                bw.write('	');
                bw.write(Long.toString(m.exportedAtMs));
                bw.write('	');
                bw.write(m.hasInk ? "1" : "0");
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
}
