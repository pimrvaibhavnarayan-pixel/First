# LiteBoardFinal_3 (`LiteBoard.apk`)

Clean-scratch, modular, low-RAM classroom whiteboard (`com.classroom.liteboard`) engineered for Senses `75IP1000` (Android 8.0 API 26, ~512 MB free RAM).

## Core Architecture & Fixes

1. **Launcher App Icon (`ic_launcher` & `ic_launcher_round`):** Proper `108dp × 108dp` adaptive icon foreground & background vectors (`mipmap-anydpi-v26/`) paired with anti-aliased PNG raster fallbacks across `mipmap-mdpi` through `mipmap-xxxhdpi`.
2. **Decoupled `CanvasStyleState` & `ViewportTransform`:** Background color, grid toggle, and template mode (`Plain`, `Ruled`, `Graph`, `Dot-Grid`) are strictly isolated from viewport transform and gesture handling—2-finger pan/zoom never resets or alters the active background.
3. **World-Space Patterns vs. One-Time Static Graph:** `Grid`, `Ruled`, and `Dot-Grid` scale and pan smoothly with the teacher's ink in world space (zero `Bitmap`/`BitmapShader` allocations). Selecting `Graph` applies a one-time, non-pannable 4-quadrant Cartesian graph centered at `(W/2, H/2)` with double-headed arrows (`<----->`) at all 4 ends and unlabeled tick marks, locking pan/zoom on that slide and resetting back to the normal persistent background when tapping `+` or reopening.
4. **Full Pan & Zoom in Eraser Mode (Including Area Eraser):** `GestureController` arbitrates 2-finger pinch-zoom and pan before tool dispatch across all 1-finger tools (Thin Pen, Thick Pen, Area Eraser, Stroke Eraser), with a 200ms rollback guard so pinching in Area Eraser mode never punches accidental holes in writing.
5. **Quit Safely & 15-Minute Post-Period Chronological PDF Export:** Commits session pages to the active period's Subject folder (`Subject 1`..`Subject 7` or `OtherTeacherJunk`), resets UI session state to a single blank `1/1` slide on reopen, and bundles all pages recorded in that period's window in chronological order into `/sdcard/SensesNotes/FinalPDFs/<period>_<timestamp>.pdf`.
