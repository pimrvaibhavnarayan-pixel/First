# LiteBoardFinal_3.1 (`LiteBoard.apk`)

Hardware-tuned classroom whiteboard (`com.classroom.liteboard`) engineered for 75-inch 4K passive-IR Senses panels (dual-core ARM Cortex-A73, ~500 MB free RAM, Android 8.0–12).

## What Changed in `LiteBoardFinal_3.1`

1. **Static Screen-Space Grid in `PLAIN` + Grid ON:** Grid lines stay completely stationary across the full 4K screen while pinch-zooming and panning—only pen strokes scale bigger/smaller and move left/right/up/down (exact pre-`Final_2` behavior for math & notes). `Ruled` and `Dot-Grid` continue scaling/panning with ink in world space; one-time `Graph` stays centered and locked.
2. **4–5+ Finger Hand Wipe on 75-Inch Passive IR:** Placing a flat hand or 4–5+ fingers on the panel immediately activates Hand/Palm Erase across the fingers' bounding area (max 3 simultaneous pen strokes, zero pressure queries).
3. **Locked 45 FPS Pacing & Fill-Rate / Bandwidth / Thermal Optimizations:**
   - `Choreographer` 45 FPS frame pacer (`22.22 ms` interval) coalesces <6 ms passive IR packets into steady 45 fps frames regardless of CPU burst/throttle.
   - `getWindow().setBackgroundDrawable(null)` + `LAYER_TYPE_NONE` eliminate a full-screen 4K GPU overdraw pass and avoid ~33 MB offscreen texture allocation.
   - Pre-blended opaque pattern RGB colors eliminate GPU alpha-blending read-modify-write overhead on grid/ruled/dot lines.
   - O(1) incremental live stroke `Path` updating + IR micro-jitter filtering cut per-frame CPU tessellation and vertex bandwidth.
   - Touch-idle yielding in `ExportCoordinator` defers background PDF/upload work while the teacher is actively writing.
