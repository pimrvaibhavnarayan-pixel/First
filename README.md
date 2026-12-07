# LiteBoard_Final_2 (`LiteBoard.apk`)

Minor final refinement on `LiteBoard_Final_1` for Senses `75IP1000` & low-RAM Android 8.0+ boards.

1. **"Quit Safely" & Chronological Period Append:** Flushes session pages to the active period/subject folder, resets active UI session state so reopening starts at a single blank `1/1` slide (`PLAIN`), and appends any subsequent pages written in the same period in exact chronological order when the 15-minute post-period PDF export runs.
2. **Static Non-Pannable Cartesian Graph (`ic_bg_bucket`):** Adds `Plain`, `Ruled`, `Graph`, and `Dot-Grid` options to the background bucket popup using zero-bitmap procedural `FloatArray` rendering (`PatternRenderer`). Selecting `Graph` centers `(0, 0)` on the viewport with double-headed arrows (`<----->`) on X/Y axes and unlabeled perpendicular tick marks, locks pan/zoom while active, resets to `PLAIN` on `+` or reopen after "Quit Safely", and renders identically in exported PDFs.
