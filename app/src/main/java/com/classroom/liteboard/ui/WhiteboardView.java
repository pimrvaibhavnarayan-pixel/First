package com.classroom.liteboard.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;
import com.classroom.liteboard.export.PdfExporter;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import com.classroom.liteboard.util.AppPrefs;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * LiteBoard_Final_2 Crash-Hardened, Ultra-Low-RAM Vector Whiteboard Surface.
 *
 * Updates in LiteBoard_Final_2:
 * - Procedural per-slide patterns (PLAIN, RULED, GRAPH, DOT_GRID) rendered via PatternRenderer
 *   with zero Bitmap or BitmapShader allocations.
 * - Static non-pannable GRAPH mode: locks pan & zoom (1.0x scale, 0,0 offset) whenever the
 *   active slide has CanvasPattern.GRAPH so the centered 4-quadrant graph, double-headed arrows,
 *   and unlabeled axis ticks stay locked and strokes never drift off the axes.
 */
public final class WhiteboardView extends View {
    public static final int TOOL_THIN_PEN = 0;
    public static final int TOOL_THICK_PEN = 1;
    public static final int TOOL_STROKE_ERASER = 2;
    public static final int TOOL_AREA_ERASER = 3;

    public static final int CHUNK_SIZE = 7;
    private static final int MAX_UNDO_STEPS = 20;
    private static final int MAX_SIMULTANEOUS_POINTERS = 3;

    private static final float PALM_TOUCH_MAJOR_THRESHOLD = 105f;
    private static final float PALM_TOUCH_MINOR_THRESHOLD = 85f;
    private static final float PALM_SIZE_THRESHOLD = 0.45f;
    private static final float PALM_CLUSTER_MAX_SPAN = 420f;
    private static final float MIN_ZOOM = 0.35f;
    private static final float MAX_ZOOM = 4.0f;

    public interface OnCanvasChangedListener {
        void onUndoRedoStateChanged(boolean canUndo, boolean canRedo);
        void onStrokeCommitted(int totalUserStrokesOnSlide, boolean reachedChunkBoundary);
    }

    private final Object strokeLock = new Object();
    private final float density;
    private SlideData currentSlide;
    private Bitmap backingBitmap;
    private Canvas backingCanvas;
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect();

    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint gridPaint = new Paint();
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint eraserOutlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path activePath = new Path();
    private final Path tempPath = new Path();

    private int activeTool = TOOL_THIN_PEN;
    private int thinPenColor = 0xFFFFFFFF;
    private float thinPenWidth = AppPrefs.DEFAULT_THIN_WIDTH;
    private int thickPenColor = 0xFFF2E21C;
    private float thickPenWidth = AppPrefs.DEFAULT_THICK_WIDTH;
    private float areaEraserSize = AppPrefs.DEFAULT_ERASER_SIZE;
    private float strokeEraserRadius = 36f;
    private boolean multiFingerMode = false;

    private final SparseArray<Stroke> activeStrokes = new SparseArray<>(4);
    private long firstPointerDownMs = 0L;

    private boolean gestureIsPalmErase = false;
    private boolean gestureIsPanZoom = false;
    private boolean gestureErasedAnyStroke = false;
    private List<Stroke> preEraseSnapshot;

    private boolean showEraserOutline = false;
    private final RectF eraserOutlineVirtual = new RectF();
    private final RectF reusableStepRect = new RectF();

    private float zoomScale = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private float prevMidX = 0f;
    private float prevMidY = 0f;
    private float prevSpan = 0f;

    private final Deque<List<Stroke>> undoStack = new ArrayDeque<>();
    private final Deque<List<Stroke>> redoStack = new ArrayDeque<>();
    private OnCanvasChangedListener changeListener;

    private float baseScaleX = 1f;
    private float baseScaleY = 1f;
    private float bitmapScaleX = 1f;
    private float bitmapScaleY = 1f;

    public WhiteboardView(Context context) {
        super(context);
        this.density = Math.max(1f, context.getResources().getDisplayMetrics().density);
        gridPaint.setColor(0x16FFFFFF);
        gridPaint.setStrokeWidth(1.5f);

        activePaint.setStyle(Paint.Style.STROKE);
        activePaint.setStrokeCap(Paint.Cap.ROUND);
        activePaint.setStrokeJoin(Paint.Join.ROUND);

        eraserOutlinePaint.setStyle(Paint.Style.STROKE);
        eraserOutlinePaint.setColor(0xB8FFFFFF);
        eraserOutlinePaint.setStrokeWidth(1.5f * density);

        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    public void setOnCanvasChangedListener(OnCanvasChangedListener listener) {
        this.changeListener = listener;
    }

    public boolean isGraphLocked() {
        synchronized (strokeLock) {
            return currentSlide != null && currentSlide.isStaticGraph();
        }
    }

    public void setSlide(SlideData slide) {
        synchronized (strokeLock) {
            if (this.currentSlide != null) {
                this.currentSlide.clearCachedPaths();
            }
            this.currentSlide = slide;
            this.activeStrokes.clear();
            this.undoStack.clear();
            this.redoStack.clear();
            this.showEraserOutline = false;
            this.gestureIsPalmErase = false;
            this.gestureIsPanZoom = false;
            this.zoomScale = 1.0f;
            this.panX = 0f;
            this.panY = 0f;
        }
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
    }

    public SlideData getCurrentSlide() {
        synchronized (strokeLock) {
            return currentSlide;
        }
    }

    public SlideData snapshotCurrentSlide() {
        synchronized (strokeLock) {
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
        synchronized (strokeLock) {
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
        synchronized (strokeLock) {
            if (currentSlide != null && currentSlide.isStaticGraph()) {
                this.multiFingerMode = false;
                this.gestureIsPanZoom = false;
                return;
            }
            this.multiFingerMode = enabled;
            if (enabled) {
                this.gestureIsPanZoom = false;
            }
        }
    }

    public boolean isMultiFingerMode() {
        return multiFingerMode;
    }

    public void resetZoomAndPan() {
        synchronized (strokeLock) {
            this.zoomScale = 1.0f;
            this.panX = 0f;
            this.panY = 0f;
            this.gestureIsPanZoom = false;
        }
        redrawAllToBacking();
        invalidate();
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

    public void setBackgroundStyle(int color, boolean gridEnabled, CanvasPattern pattern) {
        synchronized (strokeLock) {
            if (currentSlide == null) return;
            CanvasPattern safePat = pattern != null ? pattern : CanvasPattern.PLAIN;
            currentSlide.backgroundColor = color;
            currentSlide.gridEnabled = gridEnabled;
            currentSlide.pattern = safePat;
            currentSlide.updatedAtMs = System.currentTimeMillis();
            if (safePat == CanvasPattern.GRAPH) {
                // Static non-pannable graph locks view matrix to (1.0x, 0, 0)
                this.zoomScale = 1.0f;
                this.panX = 0f;
                this.panY = 0f;
                this.gestureIsPanZoom = false;
                this.multiFingerMode = false;
            }
        }
        redrawAllToBacking();
        invalidate();
    }

    public boolean canUndo() {
        synchronized (strokeLock) {
            return !undoStack.isEmpty();
        }
    }

    public boolean canRedo() {
        synchronized (strokeLock) {
            return !redoStack.isEmpty();
        }
    }

    public void undo() {
        int count = -1;
        synchronized (strokeLock) {
            if (currentSlide == null || undoStack.isEmpty()) return;
            redoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(redoStack);
            List<Stroke> prev = undoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(prev);
            currentSlide.chunkStrokeCounter = 0;
            currentSlide.updatedAtMs = System.currentTimeMillis();
            count = currentSlide.userStrokeCounter;
        }
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
        if (count >= 0) notifyStrokeCommitted(count, false);
    }

    public void redo() {
        int count = -1;
        synchronized (strokeLock) {
            if (currentSlide == null || redoStack.isEmpty()) return;
            undoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(undoStack);
            List<Stroke> next = redoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(next);
            currentSlide.updatedAtMs = System.currentTimeMillis();
            count = currentSlide.userStrokeCounter;
        }
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
        if (count >= 0) notifyStrokeCommitted(count, false);
    }

    public void clearPageVisualOnly() {
        synchronized (strokeLock) {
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
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;

        baseScaleX = (float) w / PdfExporter.VIRTUAL_W;
        baseScaleY = (float) h / PdfExporter.VIRTUAL_H;

        allocateBackingBitmapSafely(w, h);
        redrawAllToBacking();
    }

    private void allocateBackingBitmapSafely(int viewW, int viewH) {
        int[][] tiers = {
                {Math.min(viewW, 1920), Math.min(viewH, 1080)},
                {Math.min(viewW, 1280), Math.min(viewH, 720)},
                {Math.min(viewW, 960),  Math.min(viewH, 540)}
        };

        if (backingBitmap != null && !backingBitmap.isRecycled()) {
            if (backingBitmap.getWidth() == tiers[0][0] && backingBitmap.getHeight() == tiers[0][1]) {
                dstRect.set(0, 0, viewW, viewH);
                return;
            }
            backingBitmap.recycle();
            backingBitmap = null;
            backingCanvas = null;
        }

        for (int i = 0; i < tiers.length; i++) {
            int bw = Math.max(1, tiers[i][0]);
            int bh = Math.max(1, tiers[i][1]);
            try {
                backingBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.RGB_565);
                backingCanvas = new Canvas(backingBitmap);
                srcRect.set(0, 0, bw, bh);
                dstRect.set(0, 0, viewW, viewH);
                bitmapScaleX = bw / PdfExporter.VIRTUAL_W;
                bitmapScaleY = bh / PdfExporter.VIRTUAL_H;
                return;
            } catch (OutOfMemoryError oom) {
                backingBitmap = null;
                backingCanvas = null;
                System.gc();
            }
        }
    }

    private boolean isDefaultViewTransform() {
        return Math.abs(zoomScale - 1.0f) < 0.001f
                && Math.abs(panX) < 0.5f
                && Math.abs(panY) < 0.5f;
    }

    private void drawBackgroundAndPattern(Canvas canvas, int viewW, int viewH,
                                          int bgColor, boolean gridOn, CanvasPattern pattern) {
        canvas.drawColor(bgColor);
        CanvasPattern pat = pattern != null ? pattern : CanvasPattern.PLAIN;
        if (pat != CanvasPattern.PLAIN) {
            PatternRenderer.drawPattern(canvas, viewW, viewH, density, bgColor, pat);
        } else if (gridOn) {
            float stepX = Math.max(24f, 60f * baseScaleX);
            float stepY = Math.max(24f, 60f * baseScaleY);
            for (float x = stepX; x < viewW; x += stepX) {
                canvas.drawLine(x, 0f, x, viewH, gridPaint);
            }
            for (float y = stepY; y < viewH; y += stepY) {
                canvas.drawLine(0f, y, viewW, y, gridPaint);
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int viewW = getWidth();
        int viewH = getHeight();
        if (viewW <= 0 || viewH <= 0) return;

        int bgColor = SlideData.DEFAULT_BG_COLOR;
        boolean gridOn = true;
        CanvasPattern pat = CanvasPattern.PLAIN;
        synchronized (strokeLock) {
            if (currentSlide != null) {
                bgColor = currentSlide.backgroundColor;
                gridOn = currentSlide.gridEnabled;
                pat = currentSlide.pattern != null ? currentSlide.pattern : CanvasPattern.PLAIN;
                if (pat == CanvasPattern.GRAPH) {
                    zoomScale = 1.0f;
                    panX = 0f;
                    panY = 0f;
                }
            }
        }

        boolean defaultView = isDefaultViewTransform();

        if (defaultView && backingBitmap != null && !backingBitmap.isRecycled()) {
            canvas.drawBitmap(backingBitmap, srcRect, dstRect, bitmapPaint);
        } else {
            canvas.drawColor(bgColor);
            if (pat != CanvasPattern.PLAIN) {
                PatternRenderer.drawPattern(canvas, viewW, viewH, density, bgColor, pat);
            } else if (gridOn) {
                float stepX = Math.max(24f, 60f * baseScaleX);
                float stepY = Math.max(24f, 60f * baseScaleY);
                for (float x = stepX; x < viewW; x += stepX) {
                    canvas.drawLine(x, 0f, x, viewH, gridPaint);
                }
                for (float y = stepY; y < viewH; y += stepY) {
                    canvas.drawLine(0f, y, viewW, y, gridPaint);
                }
            }

            float visMinX = screenToVirtualX(0f) - 100f;
            float visMinY = screenToVirtualY(0f) - 100f;
            float visMaxX = screenToVirtualX(viewW) + 100f;
            float visMaxY = screenToVirtualY(viewH) + 100f;

            canvas.save();
            canvas.translate(panX, panY);
            canvas.scale(zoomScale * baseScaleX, zoomScale * baseScaleY);
            synchronized (strokeLock) {
                if (currentSlide != null) {
                    List<Stroke> strokes = currentSlide.strokes;
                    for (int i = 0; i < strokes.size(); i++) {
                        Stroke st = strokes.get(i);
                        if (st == null || st.count == 0) continue;
                        if (st.maxX < visMinX || st.minX > visMaxX || st.maxY < visMinY || st.minY > visMaxY) {
                            continue;
                        }
                        configurePaintForStroke(activePaint, st);
                        canvas.drawPath(st.getOrBuildCachedPath(), activePaint);
                    }
                }
            }
            canvas.restore();
        }

        // Active live strokes
        synchronized (strokeLock) {
            if (activeStrokes.size() > 0) {
                canvas.save();
                canvas.translate(panX, panY);
                canvas.scale(zoomScale * baseScaleX, zoomScale * baseScaleY);
                for (int i = 0; i < activeStrokes.size(); i++) {
                    Stroke st = activeStrokes.valueAt(i);
                    if (st == null || st.count == 0) continue;
                    configurePaintForStroke(activePaint, st);
                    st.buildPath(activePath);
                    canvas.drawPath(activePath, activePaint);
                }
                canvas.restore();
            }
        }

        // Eraser / palm thin transparent square outline
        if (showEraserOutline) {
            float l = panX + eraserOutlineVirtual.left * baseScaleX * zoomScale;
            float t = panY + eraserOutlineVirtual.top * baseScaleY * zoomScale;
            float r = panX + eraserOutlineVirtual.right * baseScaleX * zoomScale;
            float b = panY + eraserOutlineVirtual.bottom * baseScaleY * zoomScale;
            canvas.drawRect(l, t, r, b, eraserOutlinePaint);
        }
    }

    private float screenToVirtualX(float sx) {
        float denom = Math.max(0.01f, baseScaleX * zoomScale);
        return (sx - panX) / denom;
    }

    private float screenToVirtualY(float sy) {
        float denom = Math.max(0.01f, baseScaleY * zoomScale);
        return (sy - panY) / denom;
    }

    private boolean isPalmContact(MotionEvent event) {
        int count = event.getPointerCount();
        for (int i = 0; i < count; i++) {
            if (event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER) {
                return true;
            }
            float major = event.getTouchMajor(i);
            float minor = event.getTouchMinor(i);
            float size = event.getSize(i);
            if (major >= PALM_TOUCH_MAJOR_THRESHOLD
                    || minor >= PALM_TOUCH_MINOR_THRESHOLD
                    || size >= PALM_SIZE_THRESHOLD) {
                return true;
            }
        }
        if (count >= 4) {
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                float vx = screenToVirtualX(event.getX(i));
                float vy = screenToVirtualY(event.getY(i));
                if (vx < minX) minX = vx;
                if (vx > maxX) maxX = vx;
                if (vy < minY) minY = vy;
                if (vy > maxY) maxY = vy;
            }
            if ((maxX - minX) <= PALM_CLUSTER_MAX_SPAN && (maxY - minY) <= PALM_CLUSTER_MAX_SPAN) {
                return true;
            }
        }
        return false;
    }

    private void computePalmRect(MotionEvent event, RectF outRect) {
        int count = Math.max(1, event.getPointerCount());
        float sumX = 0f, sumY = 0f;
        float maxSpan = 90f;
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;

        for (int i = 0; i < count; i++) {
            float vx = screenToVirtualX(event.getX(i));
            float vy = screenToVirtualY(event.getY(i));
            sumX += vx;
            sumY += vy;
            if (vx < minX) minX = vx;
            if (vx > maxX) maxX = vx;
            if (vy < minY) minY = vy;
            if (vy > maxY) maxY = vy;
            float majorV = event.getTouchMajor(i) / Math.max(0.1f, baseScaleX * zoomScale);
            if (majorV > maxSpan) maxSpan = majorV;
        }
        float cx = sumX / count;
        float cy = sumY / count;
        float side = Math.max(84f, Math.min(240f, Math.max(maxSpan, Math.max(maxX - minX, maxY - minY) + 48f)));
        float half = side * 0.5f;
        outRect.set(cx - half, cy - half, cx + half, cy + half);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event == null || getWidth() == 0 || getHeight() == 0) {
            return true;
        }
        boolean graphLocked;
        synchronized (strokeLock) {
            if (currentSlide == null) return true;
            graphLocked = currentSlide.isStaticGraph();
            if (graphLocked) {
                zoomScale = 1.0f;
                panX = 0f;
                panY = 0f;
                gestureIsPanZoom = false;
            }
        }

        try {
            int action = event.getActionMasked();
            int actionIndex = event.getActionIndex();
            int pointerCount = event.getPointerCount();
            if (pointerCount <= 0) return true;

            if (!gestureIsPalmErase && (action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN
                    || action == MotionEvent.ACTION_MOVE)) {
                if (isPalmContact(event)) {
                    synchronized (strokeLock) {
                        for (int i = activeStrokes.size() - 1; i >= 0; i--) {
                            Stroke s = activeStrokes.valueAt(i);
                            if (s == null || s.count <= 6) {
                                activeStrokes.removeAt(i);
                            }
                        }
                    }
                    gestureIsPalmErase = true;
                    gestureIsPanZoom = false;
                    gestureErasedAnyStroke = false;
                    preEraseSnapshot = null;
                }
            }

            if (gestureIsPalmErase) {
                handlePalmErase(event, action);
                return true;
            }

            // Pan/zoom is disabled on static Graph slides
            if (!graphLocked && !multiFingerMode && (activeTool == TOOL_THIN_PEN || activeTool == TOOL_THICK_PEN)) {
                if (action == MotionEvent.ACTION_POINTER_DOWN && pointerCount == 2) {
                    long dt = System.currentTimeMillis() - firstPointerDownMs;
                    synchronized (strokeLock) {
                        if (dt < 200L) {
                            for (int i = activeStrokes.size() - 1; i >= 0; i--) {
                                Stroke s = activeStrokes.valueAt(i);
                                if (s == null || s.count <= 8) {
                                    activeStrokes.removeAt(i);
                                }
                            }
                        } else {
                            commitAllActiveStrokesLocked();
                        }
                    }
                    gestureIsPanZoom = true;
                    prevMidX = (event.getX(0) + event.getX(1)) * 0.5f;
                    prevMidY = (event.getY(0) + event.getY(1)) * 0.5f;
                    prevSpan = distance(event.getX(0), event.getY(0), event.getX(1), event.getY(1));
                    invalidate();
                    return true;
                }
                if (gestureIsPanZoom) {
                    handlePanZoom(event, action);
                    return true;
                }
            }

            if (activeTool == TOOL_STROKE_ERASER || activeTool == TOOL_AREA_ERASER) {
                handleExplicitEraser(event, action);
                return true;
            }

            handlePenDrawing(event, action, actionIndex, graphLocked);
        } catch (IllegalArgumentException ignoredPointerOob) {
        }
        return true;
    }

    private void handlePalmErase(MotionEvent event, int action) {
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            showEraserOutline = false;
            finishEraseGesture();
            gestureIsPalmErase = false;
            invalidate();
            return;
        }
        computePalmRect(event, eraserOutlineVirtual);
        showEraserOutline = true;
        eraseStrokesInsideRect(eraserOutlineVirtual);
        invalidate();
    }

    private void handlePanZoom(MotionEvent event, int action) {
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            gestureIsPanZoom = false;
            return;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            if (event.getPointerCount() <= 2) {
                gestureIsPanZoom = false;
            }
            return;
        }
        if (action == MotionEvent.ACTION_MOVE && event.getPointerCount() >= 2) {
            float curMidX = (event.getX(0) + event.getX(1)) * 0.5f;
            float curMidY = (event.getY(0) + event.getY(1)) * 0.5f;
            float curSpan = distance(event.getX(0), event.getY(0), event.getX(1), event.getY(1));

            panX += (curMidX - prevMidX);
            panY += (curMidY - prevMidY);

            if (prevSpan > 24f && curSpan > 24f) {
                float spanDiff = Math.abs(curSpan - prevSpan);
                if (spanDiff > 2.0f) {
                    float factor = curSpan / prevSpan;
                    float nextZoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoomScale * factor));
                    float applied = nextZoom / zoomScale;
                    panX = curMidX - (curMidX - panX) * applied;
                    panY = curMidY - (curMidY - panY) * applied;
                    zoomScale = nextZoom;
                }
            }

            clampPan();
            prevMidX = curMidX;
            prevMidY = curMidY;
            prevSpan = curSpan;
            invalidate();
        }
    }

    private void clampPan() {
        float w = getWidth();
        float h = getHeight();
        float scaledW = w * zoomScale;
        float scaledH = h * zoomScale;
        float marginX = w * 0.75f;
        float marginY = h * 0.75f;
        float minPanX = w - scaledW - marginX;
        float maxPanX = marginX;
        float minPanY = h - scaledH - marginY;
        float maxPanY = marginY;
        if (panX < minPanX) panX = minPanX;
        if (panX > maxPanX) panX = maxPanX;
        if (panY < minPanY) panY = minPanY;
        if (panY > maxPanY) panY = maxPanY;
    }

    private void handleExplicitEraser(MotionEvent event, int action) {
        float vx = screenToVirtualX(event.getX(0));
        float vy = screenToVirtualY(event.getY(0));

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                gestureErasedAnyStroke = false;
                preEraseSnapshot = null;
                if (activeTool == TOOL_AREA_ERASER) {
                    setSquareAt(vx, vy, areaEraserSize, eraserOutlineVirtual);
                    showEraserOutline = true;
                    eraseStrokesInsideRect(eraserOutlineVirtual);
                    invalidate();
                } else {
                    showEraserOutline = false;
                    eraseStrokesByHitTest(vx, vy, strokeEraserRadius);
                }
                break;

            case MotionEvent.ACTION_MOVE: {
                int hist = event.getHistorySize();
                if (activeTool == TOOL_AREA_ERASER) {
                    for (int h = 0; h < hist; h++) {
                        float hx = screenToVirtualX(event.getHistoricalX(0, h));
                        float hy = screenToVirtualY(event.getHistoricalY(0, h));
                        setSquareAt(hx, hy, areaEraserSize, reusableStepRect);
                        eraseStrokesInsideRect(reusableStepRect);
                    }
                    setSquareAt(vx, vy, areaEraserSize, eraserOutlineVirtual);
                    showEraserOutline = true;
                    eraseStrokesInsideRect(eraserOutlineVirtual);
                    invalidate();
                } else {
                    for (int h = 0; h < hist; h++) {
                        eraseStrokesByHitTest(
                                screenToVirtualX(event.getHistoricalX(0, h)),
                                screenToVirtualY(event.getHistoricalY(0, h)),
                                strokeEraserRadius);
                    }
                    eraseStrokesByHitTest(vx, vy, strokeEraserRadius);
                }
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                showEraserOutline = false;
                finishEraseGesture();
                invalidate();
                break;
        }
    }

    private void handlePenDrawing(MotionEvent event, int action, int actionIndex, boolean graphLocked) {
        int maxPointers = (!graphLocked && multiFingerMode) ? MAX_SIMULTANEOUS_POINTERS : 1;

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                firstPointerDownMs = System.currentTimeMillis();
                int pid = event.getPointerId(0);
                float vx = screenToVirtualX(event.getX(0));
                float vy = screenToVirtualY(event.getY(0));
                synchronized (strokeLock) {
                    activeStrokes.clear();
                    Stroke st = createActivePenStrokeLocked();
                    st.forceAddPoint(vx, vy);
                    activeStrokes.put(pid, st);
                }
                invalidate();
                break;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                if (maxPointers <= 1 || actionIndex < 0 || actionIndex >= event.getPointerCount()) return;
                int pid = event.getPointerId(actionIndex);
                float vx = screenToVirtualX(event.getX(actionIndex));
                float vy = screenToVirtualY(event.getY(actionIndex));
                synchronized (strokeLock) {
                    if (activeStrokes.size() < maxPointers && activeStrokes.get(pid) == null) {
                        Stroke st = createActivePenStrokeLocked();
                        st.forceAddPoint(vx, vy);
                        activeStrokes.put(pid, st);
                    }
                }
                invalidate();
                break;
            }

            case MotionEvent.ACTION_MOVE: {
                int pCount = event.getPointerCount();
                int hist = event.getHistorySize();
                List<Stroke> rollovers = null;

                synchronized (strokeLock) {
                    for (int i = 0; i < pCount; i++) {
                        int pid = event.getPointerId(i);
                        Stroke st = activeStrokes.get(pid);
                        if (st == null) continue;
                        for (int h = 0; h < hist; h++) {
                            st.addPoint(
                                    screenToVirtualX(event.getHistoricalX(i, h)),
                                    screenToVirtualY(event.getHistoricalY(i, h)));
                        }
                        float vx = screenToVirtualX(event.getX(i));
                        float vy = screenToVirtualY(event.getY(i));
                        st.addPoint(vx, vy);

                        if (st.isAtCapacity()) {
                            Stroke finished = commitStrokeLocked(st, false);
                            if (finished != null) {
                                if (rollovers == null) rollovers = new ArrayList<>(2);
                                rollovers.add(finished);
                            }
                            Stroke cont = createActivePenStrokeLocked();
                            cont.forceAddPoint(vx, vy);
                            activeStrokes.put(pid, cont);
                        }
                    }
                }
                if (rollovers != null && isDefaultViewTransform()) {
                    for (int i = 0; i < rollovers.size(); i++) {
                        drawStrokeOntoBacking(rollovers.get(i));
                    }
                }
                invalidate();
                break;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                if (actionIndex < 0 || actionIndex >= event.getPointerCount()) return;
                int pid = event.getPointerId(actionIndex);
                float vx = screenToVirtualX(event.getX(actionIndex));
                float vy = screenToVirtualY(event.getY(actionIndex));
                Stroke finished = null;
                int strokeCount = -1;
                boolean hitChunk = false;
                synchronized (strokeLock) {
                    Stroke st = activeStrokes.get(pid);
                    if (st != null) {
                        st.addPoint(vx, vy);
                        finished = commitStrokeLocked(st, true);
                        activeStrokes.remove(pid);
                        if (currentSlide != null) {
                            strokeCount = currentSlide.userStrokeCounter;
                            if (currentSlide.chunkStrokeCounter >= CHUNK_SIZE) {
                                hitChunk = true;
                                currentSlide.chunkStrokeCounter = 0;
                            }
                        }
                    }
                }
                if (finished != null) {
                    if (isDefaultViewTransform()) drawStrokeOntoBacking(finished);
                    invalidate();
                    notifyUndoRedo();
                    if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, hitChunk);
                }
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                List<Stroke> finishedList = new ArrayList<>(3);
                int strokeCount = -1;
                boolean hitChunk = false;
                synchronized (strokeLock) {
                    for (int i = 0; i < activeStrokes.size(); i++) {
                        int pid = activeStrokes.keyAt(i);
                        Stroke st = activeStrokes.valueAt(i);
                        int pIdx = event.findPointerIndex(pid);
                        if (pIdx >= 0 && pIdx < event.getPointerCount() && st != null) {
                            st.addPoint(screenToVirtualX(event.getX(pIdx)), screenToVirtualY(event.getY(pIdx)));
                        }
                        Stroke f = commitStrokeLocked(st, true);
                        if (f != null) finishedList.add(f);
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
                if (!finishedList.isEmpty()) {
                    if (isDefaultViewTransform()) {
                        for (int i = 0; i < finishedList.size(); i++) {
                            drawStrokeOntoBacking(finishedList.get(i));
                        }
                    }
                    invalidate();
                    notifyUndoRedo();
                    if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, hitChunk);
                }
                break;
            }
        }
    }

    private void commitAllActiveStrokesLocked() {
        for (int i = 0; i < activeStrokes.size(); i++) {
            Stroke f = commitStrokeLocked(activeStrokes.valueAt(i), true);
            if (f != null && isDefaultViewTransform()) {
                drawStrokeOntoBacking(f);
            }
        }
        activeStrokes.clear();
    }

    private Stroke commitStrokeLocked(Stroke st, boolean incrementUserCount) {
        if (currentSlide == null || st == null || st.count == 0) return null;
        if (currentSlide.strokes.size() >= SlideData.MAX_STROKES_PER_SLIDE) return null;
        pushUndoStateLocked();
        Stroke finished = st.copyTrimmed();
        currentSlide.strokes.add(finished);
        if (incrementUserCount) {
            currentSlide.userStrokeCounter++;
            currentSlide.chunkStrokeCounter++;
        }
        currentSlide.updatedAtMs = System.currentTimeMillis();
        return finished;
    }

    private Stroke createActivePenStrokeLocked() {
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

    private void eraseStrokesInsideRect(RectF rect) {
        boolean modified = false;
        synchronized (strokeLock) {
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
                    modified = true;
                }
            }
            if (modified) {
                currentSlide.updatedAtMs = System.currentTimeMillis();
            }
        }
        if (modified && isDefaultViewTransform()) {
            redrawAllToBacking();
        }
    }

    private void eraseStrokesByHitTest(float vx, float vy, float radius) {
        boolean removedAny = false;
        synchronized (strokeLock) {
            if (currentSlide == null || currentSlide.strokes.isEmpty()) return;
            for (int i = currentSlide.strokes.size() - 1; i >= 0; i--) {
                Stroke s = currentSlide.strokes.get(i);
                if (s != null && s.hitTest(vx, vy, radius)) {
                    if (!gestureErasedAnyStroke) {
                        preEraseSnapshot = cloneStrokeList(currentSlide.strokes);
                        gestureErasedAnyStroke = true;
                    }
                    currentSlide.strokes.remove(i);
                    removedAny = true;
                }
            }
            if (removedAny) {
                currentSlide.updatedAtMs = System.currentTimeMillis();
            }
        }
        if (removedAny) {
            if (isDefaultViewTransform()) redrawAllToBacking();
            invalidate();
        }
    }

    private void finishEraseGesture() {
        int strokeCount = -1;
        boolean didErase = false;
        synchronized (strokeLock) {
            if (gestureErasedAnyStroke && preEraseSnapshot != null && currentSlide != null) {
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
        if (didErase) {
            notifyUndoRedo();
            if (strokeCount >= 0) notifyStrokeCommitted(strokeCount, false);
        }
    }

    private void redrawAllToBacking() {
        if (backingCanvas == null || backingBitmap == null || backingBitmap.isRecycled()) return;
        synchronized (strokeLock) {
            if (currentSlide == null) return;
            int bw = backingBitmap.getWidth();
            int bh = backingBitmap.getHeight();
            float bDensity = density * bitmapScaleX;
            CanvasPattern pat = currentSlide.pattern != null ? currentSlide.pattern : CanvasPattern.PLAIN;

            drawBackgroundAndPattern(backingCanvas, bw, bh, currentSlide.backgroundColor,
                    currentSlide.gridEnabled, pat);

            backingCanvas.save();
            backingCanvas.scale(bitmapScaleX, bitmapScaleY);
            for (int i = 0; i < currentSlide.strokes.size(); i++) {
                Stroke st = currentSlide.strokes.get(i);
                if (st == null || st.count == 0) continue;
                configurePaintForStroke(activePaint, st);
                st.buildPath(tempPath);
                backingCanvas.drawPath(tempPath, activePaint);
            }
            backingCanvas.restore();
        }
    }

    private void drawStrokeOntoBacking(Stroke st) {
        if (backingCanvas == null || st == null || st.count == 0) return;
        backingCanvas.save();
        backingCanvas.scale(bitmapScaleX, bitmapScaleY);
        configurePaintForStroke(activePaint, st);
        st.buildPath(tempPath);
        backingCanvas.drawPath(tempPath, activePaint);
        backingCanvas.restore();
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

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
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

    public void releaseBitmap() {
        synchronized (strokeLock) {
            if (currentSlide != null) {
                currentSlide.clearCachedPaths();
            }
        }
        if (backingBitmap != null && !backingBitmap.isRecycled()) {
            backingBitmap.recycle();
            backingBitmap = null;
            backingCanvas = null;
        }
    }
}
