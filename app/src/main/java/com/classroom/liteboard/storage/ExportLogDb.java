package com.classroom.liteboard.storage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Metadata-only SQLite queue for FinalPDFs upload tracking and strict duplicate prevention.
 * Stores ONLY file path, slot label, timestamps, SHA-256, retry count, and status.
 * Never stores PDF binary blobs in SQLite.
 */
public final class ExportLogDb extends SQLiteOpenHelper {
    private static final String DB_NAME = "liteboard_exports.db";
    private static final int DB_VERSION = 3;
    private static final String TABLE = "export_log";
    private static final String TABLE_SLIDES = "exported_slides";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_UPLOADED = "UPLOADED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_LOCAL_ONLY = "LOCAL_ONLY";

    private static volatile ExportLogDb instance;

    public static final class LogEntry {
        public final long id;
        public final String filename;
        public final String localPath;
        public final String periodLabel;
        public final String slotKey;
        public final int pageCount;
        public final String sha256;
        public final long createdAt;
        public final String uploadStatus;
        public final int retryCount;
        public final String lastError;
        public final long uploadedAt;

        public LogEntry(long id, String filename, String localPath, String periodLabel,
                        String slotKey, int pageCount, String sha256, long createdAt,
                        String uploadStatus, int retryCount, String lastError, long uploadedAt) {
            this.id = id;
            this.filename = filename;
            this.localPath = localPath;
            this.periodLabel = periodLabel;
            this.slotKey = slotKey;
            this.pageCount = pageCount;
            this.sha256 = sha256;
            this.createdAt = createdAt;
            this.uploadStatus = uploadStatus;
            this.retryCount = retryCount;
            this.lastError = lastError;
            this.uploadedAt = uploadedAt;
        }
    }

    public static ExportLogDb getInstance(Context context) {
        if (instance == null) {
            synchronized (ExportLogDb.class) {
                if (instance == null) {
                    instance = new ExportLogDb(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private ExportLogDb(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE " + TABLE + " ("
                        + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + "filename TEXT NOT NULL,"
                        + "local_path TEXT NOT NULL,"
                        + "period_label TEXT NOT NULL,"
                        + "slot_key TEXT NOT NULL DEFAULT '',"
                        + "page_count INTEGER NOT NULL,"
                        + "sha256 TEXT NOT NULL,"
                        + "created_at INTEGER NOT NULL,"
                        + "upload_status TEXT NOT NULL,"
                        + "retry_count INTEGER NOT NULL DEFAULT 0,"
                        + "last_error TEXT,"
                        + "uploaded_at INTEGER NOT NULL DEFAULT 0"
                        + ");"
        );
        db.execSQL("CREATE INDEX idx_export_sha ON " + TABLE + "(sha256);");
        db.execSQL("CREATE INDEX idx_export_status ON " + TABLE + "(upload_status);");
        db.execSQL("CREATE INDEX idx_export_slot ON " + TABLE + "(slot_key);");
        createSlidesTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            createSlidesTable(db);
        }
        if (oldVersion < 3) {
            try {
                db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN slot_key TEXT NOT NULL DEFAULT '';");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_export_slot ON " + TABLE + "(slot_key);");
            } catch (Throwable ignored) {
            }
            // Upgrade any old JUNK_LOCAL_ONLY entries so nothing is skipped from Drive upload
            try {
                ContentValues cv = new ContentValues();
                cv.put("upload_status", STATUS_PENDING);
                db.update(TABLE, cv, "upload_status=?", new String[]{"JUNK_LOCAL_ONLY"});
            } catch (Throwable ignored) {
            }
        }
    }

    private static void createSlidesTable(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_SLIDES + " ("
                        + "file_path TEXT PRIMARY KEY,"
                        + "last_mod_ms INTEGER NOT NULL,"
                        + "exported_at INTEGER NOT NULL"
                        + ");"
        );
    }

    public synchronized boolean isSlideFileAlreadyExported(String filePath, long lastModMs) {
        if (filePath == null) return false;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT last_mod_ms FROM " + TABLE_SLIDES + " WHERE file_path=? LIMIT 1",
                new String[]{filePath})) {
            if (c.moveToFirst()) {
                return c.getLong(0) >= lastModMs;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public synchronized void markSlideFilesExported(List<File> files) {
        if (files == null || files.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            long now = System.currentTimeMillis();
            db.beginTransaction();
            try {
                for (int i = 0; i < files.size(); i++) {
                    File f = files.get(i);
                    ContentValues cv = new ContentValues();
                    cv.put("file_path", f.getAbsolutePath());
                    cv.put("last_mod_ms", f.lastModified());
                    cv.put("exported_at", now);
                    db.insertWithOnConflict(TABLE_SLIDES, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Throwable ignored) {
        }
    }

    public synchronized boolean isUploadedSha(String sha256) {
        if (sha256 == null || sha256.isEmpty()) return false;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM " + TABLE + " WHERE sha256=? AND upload_status=? LIMIT 1",
                new String[]{sha256, STATUS_UPLOADED})) {
            return c.moveToFirst();
        } catch (Throwable e) {
            return false;
        }
    }

    public synchronized boolean hasPendingOrUploadedSha(String sha256) {
        if (sha256 == null || sha256.isEmpty()) return false;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM " + TABLE + " WHERE sha256=? AND (upload_status=? OR upload_status=? OR upload_status=?) LIMIT 1",
                new String[]{sha256, STATUS_UPLOADED, STATUS_PENDING, STATUS_FAILED})) {
            return c.moveToFirst();
        } catch (Throwable e) {
            return false;
        }
    }

    public synchronized long insertExport(String filename, String localPath, String periodLabel,
                                          String slotKey, int pageCount, String sha256, String initialStatus) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("filename", filename);
            cv.put("local_path", localPath);
            cv.put("period_label", periodLabel);
            cv.put("slot_key", slotKey != null ? slotKey : "");
            cv.put("page_count", pageCount);
            cv.put("sha256", sha256);
            cv.put("created_at", System.currentTimeMillis());
            cv.put("upload_status", initialStatus);
            cv.put("retry_count", 0);
            cv.put("last_error", "");
            cv.put("uploaded_at", 0L);
            return getWritableDatabase().insert(TABLE, null, cv);
        } catch (Throwable e) {
            return -1L;
        }
    }

    public synchronized List<LogEntry> getPendingUploads(int maxRetries) {
        List<LogEntry> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,filename,local_path,period_label,slot_key,page_count,sha256,created_at,upload_status,retry_count,last_error,uploaded_at "
                        + "FROM " + TABLE
                        + " WHERE (upload_status=? OR upload_status=?) AND retry_count < ? ORDER BY created_at ASC",
                new String[]{STATUS_PENDING, STATUS_FAILED, Integer.toString(maxRetries)})) {
            while (c.moveToNext()) {
                out.add(readCursor(c));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public synchronized int countPending() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM " + TABLE + " WHERE upload_status=? OR upload_status=?",
                new String[]{STATUS_PENDING, STATUS_FAILED})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Throwable e) {
            return 0;
        }
    }

    public synchronized void markUploaded(long id) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("upload_status", STATUS_UPLOADED);
            cv.put("last_error", "");
            cv.put("uploaded_at", System.currentTimeMillis());
            getWritableDatabase().update(TABLE, cv, "_id=?", new String[]{Long.toString(id)});
        } catch (Throwable ignored) {
        }
    }

    public synchronized void markFailed(long id, int nextRetryCount, String error) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("upload_status", STATUS_FAILED);
            cv.put("retry_count", nextRetryCount);
            cv.put("last_error", error != null ? error : "Upload error");
            getWritableDatabase().update(TABLE, cv, "_id=?", new String[]{Long.toString(id)});
        } catch (Throwable ignored) {
        }
    }

    public synchronized void promoteLocalAndFailedToPending() {
        try {
            ContentValues cv = new ContentValues();
            cv.put("upload_status", STATUS_PENDING);
            cv.put("retry_count", 0);
            getWritableDatabase().update(TABLE, cv, "upload_status=? OR upload_status=?",
                    new String[]{STATUS_FAILED, STATUS_LOCAL_ONLY});
        } catch (Throwable ignored) {
        }
    }

    private static LogEntry readCursor(Cursor c) {
        return new LogEntry(
                c.getLong(0),
                c.getString(1),
                c.getString(2),
                c.getString(3),
                c.getString(4),
                c.getInt(5),
                c.getString(6),
                c.getLong(7),
                c.getString(8),
                c.getInt(9),
                c.getString(10),
                c.getLong(11)
        );
    }
}
