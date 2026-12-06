# LiteBoard_Final_1 (`LiteBoard.apk`)

Generic, ultra-low-RAM, crash-hardened native Android classroom whiteboard (`com.classroom.liteboard`) engineered for Senses `75IP1000` and low-RAM Android 8.0+ (API 26+) smart boards.

## Final Build Highlights

1. **Static Full-Screen Grid Lines & Clean Zoom-Out**: Background grid lines remain completely static across the full viewport during zoom-in, zoom-out, and directional panning. Zoomed/panned ink renders as crisp frustum-culled cached vector paths (eliminating the zoom-out top-left box artifact).
2. **Generic Mon–Fri IST Timetable & Subject Folders**: Preloaded with the generic Mon–Fri timetable (`Subject 1`..`Subject 7` folders under `/sdcard/SensesNotes/Subjects/`, `NO SAVES` break window, and conflict-corrected `12:10–13:00` / `13:00–13:30`). Teachers can rename periods, adjust times, toggle `NO SAVES`, or append extra periods with **`+`** inside PIN `1422` **Export settings**.
3. **7-Stroke Chunking & Active-Period Routing**: Every 7th stroke checkpoints against the live IST clock and routes only to the currently running period (never back into an already-ended period during its 15-minute cool-down). Pressing **Undo** resets the chunk counter back to 1.
4. **Silent, Alarm-Free 15-Minute Post-Period Export & Drive Upload**: Zero `AlarmManager` alarms and zero annoying export popups. A single low-priority daemon ticker checks every 60 seconds while the app is running, bundles finished periods 15 minutes after `periodEnd` into `/sdcard/SensesNotes/FinalPDFs/<period>_<pdfCreationTimestamp>.pdf`, includes `deleted_*.slb` snapshots and `otherTeacherJunk` PDFs (uploaded on Mon–Fri working days as soon as the app runs), and prevents duplicate uploads via SHA-256 + SQLite tracking.
5. **Deep Low-RAM & Crash Hardening**: Streaming ~32 KB RAM Google Drive uploader (replacing multi-megabyte Base64 heap spikes), `RGB_565` bitmap OOM step-down fallback, lazy `Path` caching with `onTrimMemory` cleanup, pointer-index bounds guards, atomic `.tmp` -> rename writes, and daily `.txt` operational logs in `/sdcard/SensesNotes/Logs/`.

## Build via GitHub Actions

Push `LiteBoard_Final_1/` contents to `main`, run **Build Signed LiteBoard_Final_1 APK**, and download **`LiteBoard.apk`** from the **`LiteBoard_Final_1`** artifact.
