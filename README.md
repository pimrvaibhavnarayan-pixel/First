# SensesLiteBoard — Milestone 1.1 (Stability & After-Hours Junk Isolation)

Ultra-lightweight, crash-hardened native Android whiteboard for the **Senses 75IP1000** interactive panel (**Android 8.0.0 / API 26**, ARM64, ~512 MB free RAM).

## What Changed in Milestone 1.1

1. **RAM Optimization & Crash Prevention (Icons Unchanged)**
   - Cut backing bitmap RAM in half by switching to `RGB_565` (~4.1 MB at 1080p vs. ~8.3 MB) with automatic OOM tier fallback (`1920x1080 -> 1280x720 -> 960x540 -> direct vector draw`).
   - Added `strokeLock` synchronization across `onTouchEvent`, `onDraw`, and background `snapshotCurrentSlide()` so scheduled exports firing mid-stroke can never cause array/concurrency crashes.
   - Added `flushPendingIoBlocking()` barrier before every export so async `+` slide saves are always on disk before PDF generation starts.
   - Added `onTrimMemory()` / `onLowMemory()` undo-stack trimming, `MAX_POINTS_PER_STROKE` seamless rollover, corrupt `.slb` tail recovery, `BadTokenException`-safe popups/dialogs, and `CrashGuard` emergency slide flush + `/sdcard/SensesNotes/crash_log.txt`.
2. **Strict Period Chunking + `{date}_otherTeacherJunk.pdf`**
   - Mon–Fri IST period exports save cleanly into `/sdcard/SensesNotes/Outbox/`:
     - `YYYY-MM-DD_Period1.pdf` (10:35 AM)
     - `YYYY-MM-DD_Period2.pdf` (11:15 AM)
     - `YYYY-MM-DD_Period3.pdf` (1:00 PM)
     - `YYYY-MM-DD_Period4.pdf` (2:30 PM)
     - `YYYY-MM-DD_Period5.pdf` (3:10 PM)
   - Anything written **after 3:10 PM IST** (or on weekends / leftover from an earlier date) is automatically isolated into `{originalDate}_otherTeacherJunk.pdf` at the 4:45 PM sweep AND on boot / before Period 1, tagged `JUNK_LOCAL_ONLY` so it never contaminates your morning periods or uploads to students' Drive.

## Build via GitHub Actions

Push `SensesLiteBoard-v1.1/` contents to your GitHub repo's `main` branch and download **`SensesLiteBoard-Milestone1.1-APK`** (`SensesLiteBoard-v1.1.0-m1.1-signed.apk`) from the **Actions** tab.
