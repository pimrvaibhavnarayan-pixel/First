# SensesLiteBoard — Milestone 1.2

Ultra-lightweight, crash-hardened native Android whiteboard (`com.classroom.liteboard`) for the **Senses 75IP1000** interactive panel (**Android 8.0.0 / API 26**, ARM64, ~512 MB free RAM).

## Milestone 1.2 Highlights

1. **Ink-Only Square Area Eraser & Palm Erasing**: Vector segment clipping erases only ink strokes—never background color or grid lines. Visible thin transparent square outline follows the finger/stylus across 3 sizes (**Small**, **Medium/Default**, **Large**). Palm/hand contact erases ink in any tool/mode while prioritizing 3 small fingers in 3-finger writing mode.
2. **Pen Thicknesses & Low-RAM Preference Memory**: 7 Thin Pen levels (`1.8` to `18.0`, with `3.0` as level 2) and 4 Thick Pen levels (`16.0` to `52.0`), persisted immediately in `<1 KB` `SharedPreferences`.
3. **1-Finger vs. 3-Finger Writing Toggle**: 1-finger mode supports writing, standard pinch-to-zoom (spread = zoom in, pinch = zoom out), and two-finger panning in all directions; 3-finger mode tracks up to 3 independent simultaneous strokes by `pointerId` with pinch/pan disabled.
4. **PIN `1422` Teacher Export Settings & Editable Timetable**: Hides export, schedule, log, and Drive options from the normal UI. Inside **Menu → Export settings (PIN 1422)**, teachers can trigger manual export, **edit Mon–Fri IST period times** without rebuilding the app, configure the Google Drive bridge, and retry queued uploads. Daily `.txt` logs write to `/sdcard/SensesNotes/Logs/YYYY-MM-DD_log.txt`.
5. **Dynamic Period-Folder Saving & Non-Destructive Trash**: Fixed folders `/sdcard/SensesNotes/Periods/Period1`..`Period5` + `OtherTeacherJunk`. New slides auto-save after `>15` strokes every 4.5 minutes (replacing timestamped `.slb`) and on `+` or manual floppy-disk tap (which restarts the 4.5-min timer). Editing earlier slides overwrites in place per stroke without changing filename/timestamp. Trash saves `deleted_<timestamp>_<slideId>.slb` (included in period PDF export) without creating empty files.

## Build via GitHub Actions

Push `SensesLiteBoard/` contents to `main` and download **`SensesLiteBoard-Milestone1.2-APK`** (`SensesLiteBoard-v1.2.0-m1.2-signed.apk`) from **Actions**.
