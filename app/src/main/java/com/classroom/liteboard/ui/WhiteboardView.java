package com.classroom.liteboard.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.SparseArray;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.CanvasStyleState;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import com.classroom.liteboard.model.ViewportTransform;
import com.classroom.liteboard.util.AppPrefs;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * LiteBoardFinal_3.1 Ultra-Optimized 45 FPS Vector Whiteboard Surface for Senses 75" 4K Panel.
 *
 * Performance & UX Guarantees:
 * 1. Steady 45 FPS Frame Pacing (FRAME_INTERVAL_NS = 22.22 ms): coalesces high-frequency
 *    <6 ms passive IR touch events into at most 45 GPU frames/sec regardless of CPU burst/throttle,
 *    cutting 4K fill-rate & memory bandwidth by 25% and preventing A73 thermal throttling.
 * 2. Zero Extra Layer / Overdraw: explicitly sets LAYER_TYPE_NONE (no offscreen 4K GPU texture).
 * 3. O(1) Live Vector Drawing: uses Stroke.getOrUpdateLivePath() so active strokes never
 *    re-tessellate from index 0 on every frame (up to 3 simultaneous strokes).
 * 4. PLAIN + Grid ON: static full-screen grid in screen space (only pen strokes zoom & pan,
 *    matching pre-Final_2 behavior); RULED & DOT_GRID pan/zoom with ink; GRAPH stays locked.
 * 5. Multi-Finger Hand Erase: placing a hand / 4–5+ fingers on the 75" board computes the
 *    bounding square across all touching fingers and wipes smoothly across the board.
 */
public final class WhiteboardView extends View implements GestureController.Host {
    public static final int TOOL_THIN_PEN = 0;
    public static final int TOOL_THICK_PEN = 1;
    public static final int TOOL_STROKE_ERASER = 2;
    public static final int TOOL_AREA_ERASER = 3;

    public static final int CHUNK_SIZE = 7;
    private static final int MAX_UNDO_STEPS = 20;
    private static final int MAX_SIMULTANEOUS_POINTERS = 3;

    // Steady 45 FPS cap (1_000_000_000L / 45L = 22_222_222 ns)
    private static final long FRAME_INTERVAL_NS = 22_222_222L;

    public interface OnCanvasChangedListener {
        void onUndoRedoStateChanged(boolean canUndo, boolean canRedo);
        void onStrokeCommitted(int totalUserStrokesOnSlide, boolean reachedChunkBoundary);
    }

    private final Object stateLock = new Object();
    private final float density;
    private final ViewportTransform viewport = new ViewportTransform();
    private final ProceduralPatternRenderer patternRenderer = new ProceduralPatternRenderer();
    private final GestureController gestureController;

    private SlideData currentSlide;

    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint eraserOutlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int activeTool = TOOL_THIN_PEN;
    private int thinPenColor = 0xFFFFFFFF;
    private float thinPenWidth = AppPrefs.DEFAULT_THIN_WIDTH;
    private int thickPenColor = 0xFFF2E21C;
    private float thickPenWidth = AppPrefs.DEFAULT_THICK_WIDTH;
    private float areaEraserSize = AppPrefs.DEFAULT_ERASER_SIZE;
    private float strokeEraserRadius = 36f;
    private boolean multiFingerMode = false;

    private final SparseArray<Stroke> activeStrokes = new SparseArray<>(4);
    private boolean gestureErasedAnyStroke = false;
    private List<Stroke> preEraseSnapshot;

    private boolean showEraserOutline = false;
    private final RectF eraserOutlineVirtual = new RectF();
    private final RectF reusableStepRect = new RectF();

    private final Deque<List<Stroke>> undoStack = new ArrayDeque<>();
    private final Deque<List<Stroke>> redoStack = new ArrayDeque<>();
    private OnCanvasChangedListener changeListener;

    // 45 FPS Choreographer Frame Pacer state
    private boolean frameDirty = false;
    private boolean frameCallbackPosted = false;
    private long lastDrawNanos = 0L;
    private final Choreographer.FrameCallback framePacerCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameCallbackPosted = false;
            if (!frameDirty) return;
            long elapsed = frameTimeNanos - lastDrawNanos;
            if (elapsed >= FRAME_INTERVAL_NS) {
                frameDirty = false;
                lastDrawNanos = frameTimeNanos;
                invalidate();
            } else {
                // Wait for next VSync until 22.22 ms budget has elapsed
                frameCallbackPosted = true;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    };

    public WhiteboardView(Context context) {
        super(context);
        // Zero extra offscreen GPU layer allocation (~33 MB bandwidth saved on 4K panel)
        setLayerType(View.LAYER_TYPE_NONE, null);
        this.density = Math.max(1f, context.getResources().getDisplayMetrics().density);
        this.gestureController = new GestureController(this);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);

        eraserOutlinePaint.setStyle(Paint.Style.STROKE);
        eraserOutlinePaint.setColor(0xB8FFFFFF);
        eraserOutlinePaint.setStrokeWidth(1.5f * density);

        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    /**
     * Paced 45 FPS invalidation for continuous touch/pan/zoom/erase streams.
     */
    private void requestPacedRedraw() {
        frameDirty = true;
        if (!frameCallbackPosted) {
            frameCallbackPosted = true;
            Choreographer.getInstance().postFrameCallback(framePacerCallback);
        }
    }

    /**
     * Immediate final frame flush on stroke lift, undo/redo, clear, slide switch, or style edit.
     */
    private void requestImmediateRedraw() {
        frameDirty = false;
        if (frameCallbackPosted) {
            Choreographer.getInstance().removeFrameCallback(framePacerCallback);
            frameCallbackPosted = false;
        }
        lastDrawNanos = System.nanoTime();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (frameCallbackPosted) {
            Choreographer.getInstance().removeFrameCallback(framePacerCallback);
            frameCallbackPosted = false;
        }
        frameDirty = false;
    }

    public void setOnCanvasChangedListener(OnCanvasChangedListener listener) {
        this.changeListener = listener;
    }

    public boolean isGraphLocked() {
        synchronized (stateLock) {
            return currentSlide != null && currentSlide.isStaticGraph();
        }
    }

    public void setSlide(SlideData slide) {
        synchronized (stateLock) {
            if (this.currentSlide != null) {
                this.currentSlide.clearCachedPaths();
            }
            this.currentSlide = slide;
            this.activeStrokes.clear();
            this.undoStack.clear();
            this.redoStack.clear();
            this.showEraserOutline = false;
            this.gestureErasedAnyStroke = false;
            this.preEraseSnapshot = null;
            this.gestureController.reset();

            boolean lockGraph = slide != null && slide.isStaticGraph();
            this.viewport.setLocked(lockGraph);
            this.viewport.reset();
            if (lockGraph) {
                this.multiFingerMode = false;
            }
        }
        requestImmediateRedraw();
        notifyUndoRedo();
    }

    public SlideData getCurrentSlide() {
        synchronized (stateLock) {
            return currentSlide;
        }
    }

    public SlideData snapshotCurrentSlide() {
        synchronized (stateLock) {
            if (currentSlide == null) return null;
            SlideData snap = currentSlide.snapshotForIo();
            for (int i = 0; i < activeStrokes.size(); i++) {
                Stroke st = activeStrokes.valueAt(i);
                if (st != null && st.count > 0) {
                    snap.strokes.add(st.copyTrimmed());
                    snap.updatedAtMs = System.currentTimeMillis();
                }
            }
            return snap;
        }
    }

    public void trimHistoryForLowMemory() {
        synchronized (stateLock) {
            redoStack.clear();
            while (undoStack.size() > 5) {
                undoStack.removeLast();
            }
            if (currentSlide != null) {
                currentSlide.clearCachedPaths();
            }
        }
        notifyUndoRedo();
    }

    public void setActiveTool(int tool) {
        this.activeTool = tool;
    }

    public int getActiveTool() {
        return activeTool;
    }

    public void setMultiFingerMode(boolean enabled) {
        synchronized (stateLock) {
            if (currentSlide != null && currentSlide.isStaticGraph()) {
                this.multiFingerMode = false;
                return;
            }
            this.multiFingerMode = enabled;
        }
    }

    public boolean isMultiFingerMode() {
        return multiFingerMode;
    }

    public void resetZoomAndPan() {
        synchronized (stateLock) {
            this.viewport.reset();
            this.gestureController.reset();
        }
        requestImmediateRedraw();
    }

    public void setThinPen(int color, float width) {
        this.thinPenColor = color;
        this.thinPenWidth = width;
    }

    public int getThinPenColor() { return thinPenColor; }
    public float getThinPenWidth() { return thinPenWidth; }

    public void setThickPen(int color, float width) {
        this.thickPenColor = color;
        this.thickPenWidth = width;
    }

    public int getThickPenColor() { return thickPenColor; }
    public float getThickPenWidth() { return thickPenWidth; }

    public void setEraserSize(float size) {
        this.areaEraserSize = size;
        this.strokeEraserRadius = Math.max(24f, size * 0.75f);
    }

    public float getEraserSize() { return areaEraserSize; }

    public void setBackgroundStyle(CanvasStyleState newStyle) {
        if (newStyle == null) return;
        synchronized (stateLock) {
            if (currentSlide == null) return;
            currentSlide.style = newStyle;
            currentSlide.updatedAtMs = System.currentTimeMillis();
            boolean lockGraph = newStyle.isStaticLockedGraph();
            viewport.setLocked(lockGraph);
            if (lockGraph) {
                multiFingerMode = false;
            }
        }
        requestImmediateRedraw();
    }

    public boolean canUndo() {
        synchronized (stateLock) {
            return !undoStack.isEmpty();
        }
    }

    public boolean canRedo() {
        synchronized (stateLock) {
            return !redoStack.isEmpty();
        }
    }

    public void undo() {
        int count = -1;
        synchronized (stateLock) {
            if (currentSlide == null || undoStack.isEmpty()) return;
            redoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(redoStack);
            List<Stroke> prev = undoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(prev);
            currentSlide.chunkStrokeCounter = 0; // Resets 7-stroke chunk back to 1st of 7
            currentSlide.updatedAtMs = System.currentTimeMillis();
            count = currentSlide.userStrokeCounter;
        }
        requestImmediateRedraw();
        notifyUndoRedo();
        if (count >= 0) notifyStrokeCommitted(count, false);
    }

    public void redo() {
        int count = -1;
        synchronized (stateLock) {
            if (currentSlide == null || redoStack.isEmpty()) return;
            undoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(undoStack);
            List<Stroke> next = redoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(next);
            currentSlide.updatedAtMs = System.currentTimeMillis();
            count = currentSlide.userStrokeCounter;
        }
        requestImmediateRedraw();
        notifyUndoRedo();
        if (count >= 0) notifyStrokeCommitted(count, false);
    }

    public void clearPageVisualOnly() {
        synchronized (stateLock) {
            if (currentSlide == null) return;
            if (!currentSlide.strokes.isEmpty()) {
                pushUndoStateLocked();
                currentSlide.clearCachedPaths();
                currentSlide.strokes.clear();
            }
            currentSlide.savedFileName = "";
            currentSlide.isFinalized = false;
            currentSlide.userStrokeCounter = 0;
            currentSlide.chunkStrokeCounter = 0;
            currentSlide.updatedAtMs = System.currentTimeMillis();
        }
        requestImmediateRedraw();
        notifyUndoRedo();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        synchronized (stateLock) {
            viewport.setViewportSize(w, h);
            viewport.clampPan(w, h);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int viewW = getWidth();
        int viewH = getHeight();
        if (viewW <= 0 || viewH <= 0) return;

        CanvasStyleState style;
        synchronized (stateLock) {
            style = currentSlide != null
                    ? currentSlide.style
                    : new CanvasStyleState(SlideData.DEFAULT_BG_COLOR, true, CanvasPattern.PLAIN);
        }

        // 1. Solid opaque background (Window background is null so this is the ONLY full-screen fill!)
        canvas.drawColor(style.backgroundColor);

        // 2. Screen-space static templates (NEVER move or scale with ink pan/zoom):
        //    - GRAPH: centered 4-quadrant Cartesian axes + arrows + unlabeled ticks
        //    - PLAIN with Grid ON: static full-screen math/notes grid (exact pre-Final_2 behavior!)
        if (style.pattern == CanvasPattern.GRAPH) {
            patternRenderer.drawStaticViewportGraph(canvas, viewW, viewH, density, style.backgroundColor);
        } else if (style.pattern == CanvasPattern.PLAIN && style.gridEnabled) {
            patternRenderer.drawStaticPlainGrid(canvas, viewW, viewH,
                    viewport.getBaseScaleX(), viewport.getBaseScaleY(), style.backgroundColor);
        }

        // 3. Transformed World-Space layer: RULED / DOT_GRID patterns + all committed & active ink strokes
        float visMinX = viewport.screenToVirtualX(0f) - 100f;
        float visMinY = viewport.screenToVirtualY(0f) - 100f;
        float visMaxX = viewport.screenToVirtualX(viewW) + 100f;
        float visMaxY = viewport.screenToVirtualY(viewH) + 100f;

        canvas.save();
        viewport.applyToCanvas(canvas);

        if (style.pattern == CanvasPattern.RULED || style.pattern == CanvasPattern.DOT_GRID) {
            patternRenderer.drawWorldSpacePattern(canvas, style, viewport, viewW, viewH);
        }

        synchronized (stateLock) {
            if (currentSlide != null) {
                List<Stroke> strokes = currentSlide.strokes;
                int size = strokes.size();
                for (int i = 0; i < size; i++) {
                    Stroke st = strokes.get(i);
                    if (st == null || st.count == 0) continue;
                    if (st.maxX < visMinX || st.minX > visMaxX || st.maxY < visMinY || st.minY > visMaxY) {
                        continue;
                    }
                    configurePaintForStroke(strokePaint, st);
                    canvas.drawPath(st.getOrBuildCachedPath(), strokePaint);
                }
            }
            int activeCount = activeStrokes.size();
            for (int i = 0; i < activeCount; i++) {
                Stroke st = activeStrokes.valueAt(i);
                if (st == null || st.count == 0) continue;
                configurePaintForStroke(strokePaint, st);
                canvas.drawPath(st.getOrUpdateLivePath(), strokePaint);
            }
        }
        canvas.restore();

        // 4. Thin transparent square outline during Area Eraser or Multi-Finger Hand/Palm Erase
        if (showEraserOutline) {
            float l = viewport.virtualToScreenX(eraserOutlineVirtual.left);
            float t = viewport.virtualToScreenY(eraserOutlineVirtual.top);
            float r = viewport.virtualToScreenX(eraserOutlineVirtual.right);
            float b = viewport.virtualToScreenY(eraserOutlineVirtual.bottom);
            canvas.drawRect(l, t, r, b, eraserOutlinePaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        synchronized (stateLock) {
            if (currentSlide == null) return true;
        }
        return gestureController.onTouchEvent(event);
    }

    // ---------------------------------------------------------
    // GestureController.Host Implementation
    // ---------------------------------------------------------
    @Override
    public boolean isEraserToolActive() {
        return activeTool == TOOL_STROKE_ERASER || activeTool == TOOL_AREA_ERASER;
    }

    @Override
    public boolean isMultiFingerWritingEnabled() {
        return !isGraphLocked() && multiFingerMode;
    }

    @Override
    public ViewportTransform getViewportTransform() {
        return viewport;
    }

    @Override
    public int getViewWidth() {
        return getWidth();
    }

    @Override
    public int getViewHeight() {
        return getHeight();
    }

    @Override
    public void onPenDown(int pointerId, float screenX, float screenY) {
        float vx = viewport.screenToVirtualX(screenX);
        float vy = viewport.screenToVirtualY(screenY);
        synchronized (stateLock) {
            activeStrokes.clear();
            Stroke st = createActivePenStroke();
            st.forceAddPoint(vx, vy);
            activeStrokes.put(pointerId, st);
        }
        requestPacedRedraw();
    }

    @Override
    public void onPenPointerDown(int pointerId, float screenX, float screenY) {
        float vx = viewport.screenToVirtualX(screenX);
        float vy = viewport.screenToVirtualY(screenY);
        synchronized (stateLock) {
            if (activeStrokes.size() < MAX_SIMULTANEOUS_POINTERS && activeStrokes.get(pointerId) == null) {
                Stroke st = createActivePenStroke();
                st.forceAddPoint(vx, vy);
                activeStrokes.put(pointerId, st);
            }
        }
        requestPacedRedraw();
    }

    @Override
    public void onPenMove(MotionEvent event) {
        int pCount = event.getPointerCount();
        int hist = event.getHistorySize();
        boolean addedAny = false;
        synchronized (stateLock) {
            for (int i = 0; i < pCount; i++) {
                int pid = event.getPointerId(i);
                Stroke st = activeStrokes.get(pid);
                if (st == null) continue;
                for (int h = 0; h < hist; h++) {
                    if (st.addPoint(
                            viewport.screenToVirtualX(event.getHistoricalX(i, h)),
                            viewport.screenToVirtualY(event.getHistoricalY(i, h)))) {
                        addedAny = true;
                    }
                }
                float vx = viewport.screenToVirtualX(event.getX(i));
                float vy = viewport.screenToVirtualY(event.getY(i));
                if (st.addPoint(vx, vy)) {
                    addedAny = true;
                }

                if (st.isAtCapacity()) {
                    commitStrokeLocked(st, false);
                    Stroke cont = createActivePenStroke();
                    cont.forceAddPoint(vx, vy);
                    activeStrokes.put(pid, cont);
                    addedAny = true;
                }
            }
        }
        if (addedAny) {
            requestPacedRedraw();
        }
    }

    @Override
    public void onPenPointerUp(int pointerId, float screenX, float screenY) {
        float vx = viewport.screenToVirtualX(screenX);
        float vy = viewport.screenToVirtualY(screenY);
        boolean didCommit = false;
        int strokeCount = -1;
        boolean hitChunk = false;
        synchronized (stateLock) {
            Stroke st = activeStrokes.get(pointerId);
            if (st != null) {
                st.addPoint(vx, vy);
                didCommit = commitStrokeLocked(st, true);
                activeStrokes.remove(pointerId);
                if (currentSlide != null) {
                    strokeCount = currentSlide.userStrokeCounter;
                    if (currentSlide.chunkStrokeCounter >= CHUNK_SIZE) {
                        hitChunk = true;
                        currentSlide.chunkStrokeCounter = 0;
                    }
                }
            }
        }
        if (didCommit) {
            requestImmediateRedraw();
            notifyUndoRedo();
            if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, hitChunk);
        }
    }

    @Override
    public void onPenUpAll(MotionEvent event) {
        boolean didCommit = false;
        int strokeCount = -1;
        boolean hitChunk = false;
        synchronized (stateLock) {
            for (int i = 0; i < activeStrokes.size(); i++) {
                int pid = activeStrokes.keyAt(i);
                Stroke st = activeStrokes.valueAt(i);
                int pIdx = event.findPointerIndex(pid);
                if (pIdx >= 0 && pIdx < event.getPointerCount() && st != null) {
                    st.addPoint(viewport.screenToVirtualX(event.getX(pIdx)),
                            viewport.screenToVirtualY(event.getY(pIdx)));
                }
                if (commitStrokeLocked(st, true)) {
                    didCommit = true;
                }
            }
            activeStrokes.clear();
            if (currentSlide != null) {
                strokeCount = currentSlide.userStrokeCounter;
                if (currentSlide.chunkStrokeCounter >= CHUNK_SIZE) {
                    hitChunk = true;
                    currentSlide.chunkStrokeCounter = 0;
                }
            }
        }
        if (didCommit) {
            requestImmediateRedraw();
            notifyUndoRedo();
            if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, hitChunk);
        }
    }

    @Override
    public void onCancelBriefPenTouches(int maxPointCount) {
        synchronized (stateLock) {
            for (int i = activeStrokes.size() - 1; i >= 0; i--) {
                Stroke s = activeStrokes.valueAt(i);
                if (s == null || s.count <= maxPointCount) {
                    activeStrokes.removeAt(i);
                } else {
                    commitStrokeLocked(s, true);
                    activeStrokes.removeAt(i);
                }
            }
        }
        requestPacedRedraw();
    }

    @Override
    public void onEraseStart(int pointerId, float screenX, float screenY) {
        gestureErasedAnyStroke = false;
        preEraseSnapshot = null;
        float vx = viewport.screenToVirtualX(screenX);
        float vy = viewport.screenToVirtualY(screenY);
        if (activeTool == TOOL_AREA_ERASER) {
            setSquareAt(vx, vy, areaEraserSize, eraserOutlineVirtual);
            showEraserOutline = true;
            eraseStrokesInsideRect(eraserOutlineVirtual);
        } else {
            showEraserOutline = false;
            eraseStrokesByHitTest(vx, vy, strokeEraserRadius);
        }
        requestPacedRedraw();
    }

    @Override
    public void onEraseMove(MotionEvent event, int pointerId) {
        int idx = event.findPointerIndex(pointerId);
        if (idx < 0) idx = 0;
        float vx = viewport.screenToVirtualX(event.getX(idx));
        float vy = viewport.screenToVirtualY(event.getY(idx));
        int hist = event.getHistorySize();

        if (activeTool == TOOL_AREA_ERASER) {
            for (int h = 0; h < hist; h++) {
                float hx = viewport.screenToVirtualX(event.getHistoricalX(idx, h));
                float hy = viewport.screenToVirtualY(event.getHistoricalY(idx, h));
                setSquareAt(hx, hy, areaEraserSize, reusableStepRect);
                eraseStrokesInsideRect(reusableStepRect);
            }
            setSquareAt(vx, vy, areaEraserSize, eraserOutlineVirtual);
            showEraserOutline = true;
            eraseStrokesInsideRect(eraserOutlineVirtual);
        } else {
            for (int h = 0; h < hist; h++) {
                eraseStrokesByHitTest(
                        viewport.screenToVirtualX(event.getHistoricalX(idx, h)),
                        viewport.screenToVirtualY(event.getHistoricalY(idx, h)),
                        strokeEraserRadius);
            }
            eraseStrokesByHitTest(vx, vy, strokeEraserRadius);
        }
        requestPacedRedraw();
    }

    @Override
    public void onEraseFinish(boolean commit) {
        showEraserOutline = false;
        int strokeCount = -1;
        boolean didErase = false;
        synchronized (stateLock) {
            if (commit && gestureErasedAnyStroke && preEraseSnapshot != null && currentSlide != null) {
                undoStack.push(preEraseSnapshot);
                trimStack(undoStack);
                redoStack.clear();
                currentSlide.updatedAtMs = System.currentTimeMillis();
                strokeCount = currentSlide.userStrokeCounter;
                didErase = true;
            }
            preEraseSnapshot = null;
            gestureErasedAnyStroke = false;
        }
        requestImmediateRedraw();
        if (didErase) {
            notifyUndoRedo();
            if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, false);
        }
    }

    @Override
    public void onEraseRollback() {
        showEraserOutline = false;
        synchronized (stateLock) {
            if (gestureErasedAnyStroke && preEraseSnapshot != null && currentSlide != null) {
                currentSlide.strokes.clear();
                currentSlide.strokes.addAll(preEraseSnapshot);
            }
            preEraseSnapshot = null;
            gestureErasedAnyStroke = false;
        }
        requestImmediateRedraw();
    }

    @Override
    public void onPalmEraseMove(MotionEvent event) {
        computeHandEraseRect(event, eraserOutlineVirtual);
        showEraserOutline = true;
        eraseStrokesInsideRect(eraserOutlineVirtual);
        requestPacedRedraw();
    }

    @Override
    public void onPalmEraseFinish() {
        onEraseFinish(true);
    }

    @Override
    public void onViewportTransformed() {
        requestPacedRedraw();
    }

    // ---------------------------------------------------------
    // Internal Helpers
    // ---------------------------------------------------------
    private boolean commitStrokeLocked(Stroke st, boolean incrementUserCount) {
        if (currentSlide == null || st == null || st.count == 0) return false;
        if (currentSlide.strokes.size() >= SlideData.MAX_STROKES_PER_SLIDE) return false;
        pushUndoStateLocked();
        Stroke finished = st.copyTrimmed();
        currentSlide.strokes.add(finished);
        if (incrementUserCount) {
            currentSlide.userStrokeCounter++;
            currentSlide.chunkStrokeCounter++;
        }
        currentSlide.updatedAtMs = System.currentTimeMillis();
        return true;
    }

    private Stroke createActivePenStroke() {
        if (activeTool == TOOL_THICK_PEN) {
            return new Stroke(thickPenColor, thickPenWidth, Stroke.TYPE_THICK_PEN, 32);
        } else {
            return new Stroke(thinPenColor, thinPenWidth, Stroke.TYPE_THIN_PEN, 32);
        }
    }

    private static void setSquareAt(float cx, float cy, float sideLength, RectF out) {
        float half = sideLength * 0.5f;
        out.set(cx - half, cy - half, cx + half, cy + half);
    }

    /**
     * Computes a responsive bounding square covering a flat hand or 4–5+ fingers wiping across
     * a 75-inch 4K passive IR panel (sized between 96 and 360 virtual units).
     */
    private void computeHandEraseRect(MotionEvent event, RectF outRect) {
        int count = Math.max(1, event.getPointerCount());
        float sumX = 0f, sumY = 0f;
        float maxMajorV = 96f;
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float effScale = Math.max(0.1f, viewport.getEffectiveScaleX());

        for (int i = 0; i < count; i++) {
            float vx = viewport.screenToVirtualX(event.getX(i));
            float vy = viewport.screenToVirtualY(event.getY(i));
            sumX += vx;
            sumY += vy;
            if (vx < minX) minX = vx;
            if (vx > maxX) maxX = vx;
            if (vy < minY) minY = vy;
            if (vy > maxY) maxY = vy;
            float majorV = event.getTouchMajor(i) / effScale;
            if (majorV > maxMajorV) maxMajorV = majorV;
        }
        float cx = sumX / count;
        float cy = sumY / count;
        float fingerSpan = Math.max(maxX - minX, maxY - minY) + 56f;
        float side = Math.max(96f, Math.min(360f, Math.max(maxMajorV, fingerSpan)));
        float half = side * 0.5f;
        outRect.set(cx - half, cy - half, cx + half, cy + half);
    }

    private void eraseStrokesInsideRect(RectF rect) {
        synchronized (stateLock) {
            if (currentSlide == null || currentSlide.strokes.isEmpty()) return;
            List<Stroke> strokes = currentSlide.strokes;
            for (int i = strokes.size() - 1; i >= 0; i--) {
                Stroke s = strokes.get(i);
                if (s == null) continue;
                List<Stroke> survivors = s.eraseInsideRect(rect.left, rect.top, rect.right, rect.bottom);
                if (survivors != null) {
                    if (!gestureErasedAnyStroke) {
                        preEraseSnapshot = cloneStrokeList(strokes);
                        gestureErasedAnyStroke = true;
                    }
                    strokes.remove(i);
                    for (int k = 0; k < survivors.size(); k++) {
                        if (strokes.size() < SlideData.MAX_STROKES_PER_SLIDE) {
                            strokes.add(i + k, survivors.get(k));
                        }
                    }
                }
            }
        }
    }

    private void eraseStrokesByHitTest(float vx, float vy, float radius) {
        synchronized (stateLock) {
            if (currentSlide == null || currentSlide.strokes.isEmpty()) return;
            for (int i = currentSlide.strokes.size() - 1; i >= 0; i--) {
                Stroke s = currentSlide.strokes.get(i);
                if (s != null && s.hitTest(vx, vy, radius)) {
                    if (!gestureErasedAnyStroke) {
                        preEraseSnapshot = cloneStrokeList(currentSlide.strokes);
                        gestureErasedAnyStroke = true;
                    }
                    currentSlide.strokes.remove(i);
                }
            }
        }
    }

    private void configurePaintForStroke(Paint paint, Stroke st) {
        paint.setColor(st.color);
        paint.setAlpha(st.type == Stroke.TYPE_THICK_PEN ? 215 : 255);
        paint.setStrokeWidth(st.width);
    }

    private void pushUndoStateLocked() {
        undoStack.push(cloneStrokeList(currentSlide.strokes));
        trimStack(undoStack);
        redoStack.clear();
    }

    private static List<Stroke> cloneStrokeList(List<Stroke> src) {
        List<Stroke> copy = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            copy.add(src.get(i));
        }
        return copy;
    }

    private static void trimStack(Deque<List<Stroke>> stack) {
        while (stack.size() > MAX_UNDO_STEPS) {
            stack.removeLast();
        }
    }

    private void notifyUndoRedo() {
        if (changeListener != null) {
            changeListener.onUndoRedoStateChanged(canUndo(), canRedo());
        }
    }

    private void notifyStrokeCommitted(int totalUserStrokes, boolean reachedChunkBoundary) {
        if (changeListener != null) {
            changeListener.onStrokeCommitted(totalUserStrokes, reachedChunkBoundary);
        }
    }
}
