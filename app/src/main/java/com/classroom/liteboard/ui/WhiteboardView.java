package com.classroom.liteboard.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import com.classroom.liteboard.export.PdfExporter;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.model.Stroke;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Crash-hardened, ultra-low-RAM vector whiteboard surface (Milestone 1.1).
 * - Uses ONE reused RGB_565 backing bitmap (~4.1 MB at 1080p, half the RAM of ARGB_8888)
 *   with automatic OOM step-down fallback (1920x1080 -> 1280x720 -> 960x540).
 * - Strict strokeLock synchronization prevents race-condition crashes when a scheduled IST
 *   export snapshots the live slide while the teacher is actively writing.
 * - Handles Stroke.MAX_POINTS_PER_STROKE seamlessly by splitting long drags into continuation strokes.
 */
public final class WhiteboardView extends View {
    public static final int TOOL_THIN_PEN = 0;
    public static final int TOOL_THICK_PEN = 1;
    public static final int TOOL_STROKE_ERASER = 2;
    public static final int TOOL_AREA_ERASER = 3;

    private static final int MAX_UNDO_STEPS = 25;
    private static final float PALM_TOUCH_MAJOR_THRESHOLD = 95f;

    public interface OnCanvasChangedListener {
        void onUndoRedoStateChanged(boolean canUndo, boolean canRedo);
    }

    private final Object strokeLock = new Object();
    private SlideData currentSlide;
    private Bitmap backingBitmap;
    private Canvas backingCanvas;
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect();

    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint gridPaint = new Paint();
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path activePath = new Path();
    private final Path tempPath = new Path();
    private final RectF dirtyVirtual = new RectF();

    private int activeTool = TOOL_THIN_PEN;
    private int thinPenColor = 0xFFFFFFFF;
    private float thinPenWidth = 5.5f;
    private int thickPenColor = 0xFFF2E21C;
    private float thickPenWidth = 22f;
    private float areaEraserWidth = 48f;
    private float strokeEraserRadius = 36f;

    private Stroke currentStroke;
    private boolean gestureIsPalmErase = false;
    private boolean gestureErasedAnyStroke = false;
    private List<Stroke> preEraseSnapshot;

    private final Deque<List<Stroke>> undoStack = new ArrayDeque<>();
    private final Deque<List<Stroke>> redoStack = new ArrayDeque<>();
    private OnCanvasChangedListener changeListener;

    private float scaleToVirtualX = 1f;
    private float scaleToVirtualY = 1f;
    private float bitmapScaleX = 1f;
    private float bitmapScaleY = 1f;

    public WhiteboardView(Context context) {
        super(context);
        gridPaint.setColor(0x16FFFFFF);
        gridPaint.setStrokeWidth(1.5f);

        activePaint.setStyle(Paint.Style.STROKE);
        activePaint.setStrokeCap(Paint.Cap.ROUND);
        activePaint.setStrokeJoin(Paint.Join.ROUND);

        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    public void setOnCanvasChangedListener(OnCanvasChangedListener listener) {
        this.changeListener = listener;
    }

    public void setSlide(SlideData slide) {
        synchronized (strokeLock) {
            this.currentSlide = slide;
            this.currentStroke = null;
            this.undoStack.clear();
            this.redoStack.clear();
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

    /**
     * Thread-safe snapshot invoked by background ExportCoordinator / CrashGuard.
     */
    public SlideData snapshotCurrentSlide() {
        synchronized (strokeLock) {
            if (currentSlide == null) return null;
            SlideData snap = currentSlide.snapshotForIo();
            if (currentStroke != null && currentStroke.count > 0) {
                snap.strokes.add(currentStroke.copyTrimmed());
                snap.updatedAtMs = System.currentTimeMillis();
            }
            return snap;
        }
    }

    /**
     * Proactively frees undo/redo history when Android 8.0 signals memory pressure.
     */
    public void trimHistoryForLowMemory() {
        synchronized (strokeLock) {
            redoStack.clear();
            while (undoStack.size() > 5) {
                undoStack.removeLast();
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

    public void setThinPen(int color, float width) {
        this.thinPenColor = color;
        this.thinPenWidth = width;
    }

    public int getThinPenColor() {
        return thinPenColor;
    }

    public float getThinPenWidth() {
        return thinPenWidth;
    }

    public void setThickPen(int color, float width) {
        this.thickPenColor = color;
        this.thickPenWidth = width;
    }

    public int getThickPenColor() {
        return thickPenColor;
    }

    public float getThickPenWidth() {
        return thickPenWidth;
    }

    public void setEraserSize(float width) {
        this.areaEraserWidth = width;
        this.strokeEraserRadius = Math.max(24f, width * 0.75f);
    }

    public float getEraserSize() {
        return areaEraserWidth;
    }

    public void setBackgroundColorAndGrid(int color, boolean gridEnabled) {
        synchronized (strokeLock) {
            if (currentSlide == null) return;
            currentSlide.backgroundColor = color;
            currentSlide.gridEnabled = gridEnabled;
            currentSlide.updatedAtMs = System.currentTimeMillis();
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
        synchronized (strokeLock) {
            if (currentSlide == null || undoStack.isEmpty()) return;
            redoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(redoStack);
            List<Stroke> prev = undoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(prev);
            currentSlide.updatedAtMs = System.currentTimeMillis();
        }
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
    }

    public void redo() {
        synchronized (strokeLock) {
            if (currentSlide == null || redoStack.isEmpty()) return;
            undoStack.push(cloneStrokeList(currentSlide.strokes));
            trimStack(undoStack);
            List<Stroke> next = redoStack.pop();
            currentSlide.strokes.clear();
            currentSlide.strokes.addAll(next);
            currentSlide.updatedAtMs = System.currentTimeMillis();
        }
        redrawAllToBacking();
        invalidate();
        notifyUndoRedo();
    }

    public void clearPage() {
        synchronized (strokeLock) {
            if (currentSlide == null || currentSlide.strokes.isEmpty()) return;
            pushUndoStateLocked();
            currentSlide.strokes.clear();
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

        scaleToVirtualX = PdfExporter.VIRTUAL_W / (float) w;
        scaleToVirtualY = PdfExporter.VIRTUAL_H / (float) h;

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
                // RGB_565 uses 2 bytes/px (~4.1 MB at 1080p vs ~8.3 MB for ARGB_8888)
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

    @Override
    protected void onDraw(Canvas canvas) {
        if (backingBitmap != null && !backingBitmap.isRecycled()) {
            canvas.drawBitmap(backingBitmap, srcRect, dstRect, bitmapPaint);
        } else {
            // Direct-vector fallback if backing bitmap could not be allocated under extreme RAM pressure
            synchronized (strokeLock) {
                if (currentSlide != null) {
                    canvas.drawColor(currentSlide.backgroundColor);
                    canvas.save();
                    canvas.scale(getWidth() / PdfExporter.VIRTUAL_W, getHeight() / PdfExporter.VIRTUAL_H);
                    for (int i = 0; i < currentSlide.strokes.size(); i++) {
                        Stroke st = currentSlide.strokes.get(i);
                        if (st == null || st.count == 0) continue;
                        configurePaintForStroke(activePaint, st);
                        st.buildPath(tempPath);
                        canvas.drawPath(tempPath, activePaint);
                    }
                    canvas.restore();
                }
            }
        }

        synchronized (strokeLock) {
            if (currentStroke != null && currentStroke.count > 0) {
                canvas.save();
                canvas.scale(getWidth() / PdfExporter.VIRTUAL_W, getHeight() / PdfExporter.VIRTUAL_H);
                configurePaintForStroke(activePaint, currentStroke);
                currentStroke.buildPath(activePath);
                canvas.drawPath(activePath, activePaint);
                canvas.restore();
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event == null || getWidth() == 0 || getHeight() == 0) {
            return true;
        }
        synchronized (strokeLock) {
            if (currentSlide == null) return true;
        }

        int action = event.getActionMasked();
        float vx = event.getX() * scaleToVirtualX;
        float vy = event.getY() * scaleToVirtualY;

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                boolean isStylusEraser = event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER;
                boolean isPalm = event.getTouchMajor(0) >= PALM_TOUCH_MAJOR_THRESHOLD;
                gestureIsPalmErase = isStylusEraser || isPalm;
                gestureErasedAnyStroke = false;
                preEraseSnapshot = null;

                if (gestureIsPalmErase || activeTool == TOOL_STROKE_ERASER) {
                    eraseStrokesAt(vx, vy, gestureIsPalmErase ? strokeEraserRadius * 1.6f : strokeEraserRadius);
                } else {
                    float w;
                    synchronized (strokeLock) {
                        currentStroke = createActiveStrokeLocked();
                        currentStroke.forceAddPoint(vx, vy);
                        w = currentStroke.width;
                    }
                    invalidateVirtualPoint(vx, vy, w);
                }
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (!gestureIsPalmErase && event.getTouchMajor(0) >= PALM_TOUCH_MAJOR_THRESHOLD) {
                    boolean promoted = false;
                    synchronized (strokeLock) {
                        if (currentStroke != null && currentStroke.count <= 4) {
                            currentStroke = null;
                            gestureIsPalmErase = true;
                            promoted = true;
                        }
                    }
                    if (promoted) {
                        invalidate();
                    }
                }

                int hist = event.getHistorySize();
                if (gestureIsPalmErase || activeTool == TOOL_STROKE_ERASER) {
                    float rad = gestureIsPalmErase ? strokeEraserRadius * 1.6f : strokeEraserRadius;
                    for (int h = 0; h < hist; h++) {
                        eraseStrokesAt(event.getHistoricalX(0, h) * scaleToVirtualX,
                                event.getHistoricalY(0, h) * scaleToVirtualY, rad);
                    }
                    eraseStrokesAt(vx, vy, rad);
                } else {
                    boolean needInvalidate = false;
                    float strokeW = 0f;
                    Stroke rolloverFinished = null;
                    synchronized (strokeLock) {
                        if (currentStroke != null) {
                            float prevMinX = currentStroke.minX;
                            float prevMinY = currentStroke.minY;
                            float prevMaxX = currentStroke.maxX;
                            float prevMaxY = currentStroke.maxY;

                            for (int h = 0; h < hist; h++) {
                                currentStroke.addPoint(
                                        event.getHistoricalX(0, h) * scaleToVirtualX,
                                        event.getHistoricalY(0, h) * scaleToVirtualY
                                );
                            }
                            currentStroke.addPoint(vx, vy);

                            dirtyVirtual.set(
                                    Math.min(prevMinX, currentStroke.minX),
                                    Math.min(prevMinY, currentStroke.minY),
                                    Math.max(prevMaxX, currentStroke.maxX),
                                    Math.max(prevMaxY, currentStroke.maxY)
                            );
                            strokeW = currentStroke.width;
                            needInvalidate = true;

                            // If a continuous drag hits MAX_POINTS_PER_STROKE, commit seamlessly & continue
                            if (currentStroke.isAtCapacity()) {
                                rolloverFinished = commitStrokeLocked(currentStroke);
                                currentStroke = createActiveStrokeLocked();
                                currentStroke.forceAddPoint(vx, vy);
                            }
                        }
                    }
                    if (rolloverFinished != null) {
                        drawStrokeOntoBacking(rolloverFinished);
                    }
                    if (needInvalidate) {
                        invalidateVirtualRect(dirtyVirtual, strokeW);
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (gestureIsPalmErase || activeTool == TOOL_STROKE_ERASER) {
                    synchronized (strokeLock) {
                        if (gestureErasedAnyStroke && preEraseSnapshot != null && currentSlide != null) {
                            undoStack.push(preEraseSnapshot);
                            trimStack(undoStack);
                            redoStack.clear();
                            currentSlide.updatedAtMs = System.currentTimeMillis();
                        }
                        preEraseSnapshot = null;
                        gestureIsPalmErase = false;
                    }
                    notifyUndoRedo();
                } else {
                    Stroke finished = null;
                    synchronized (strokeLock) {
                        if (currentStroke != null) {
                            currentStroke.addPoint(vx, vy);
                            finished = commitStrokeLocked(currentStroke);
                            currentStroke = null;
                        }
                    }
                    if (finished != null) {
                        drawStrokeOntoBacking(finished);
                        invalidate();
                        notifyUndoRedo();
                    }
                }
                return true;
            }
            default:
                return super.onTouchEvent(event);
        }
    }

    private Stroke commitStrokeLocked(Stroke st) {
        if (currentSlide == null || st == null || st.count == 0) return null;
        if (currentSlide.strokes.size() >= SlideData.MAX_STROKES_PER_SLIDE) {
            return null;
        }
        pushUndoStateLocked();
        Stroke finished = st.copyTrimmed();
        currentSlide.strokes.add(finished);
        currentSlide.updatedAtMs = System.currentTimeMillis();
        return finished;
    }

    private Stroke createActiveStrokeLocked() {
        if (activeTool == TOOL_THICK_PEN) {
            return new Stroke(thickPenColor, thickPenWidth, Stroke.TYPE_THICK_PEN, 32);
        } else if (activeTool == TOOL_AREA_ERASER) {
            int bg = currentSlide != null ? currentSlide.backgroundColor : SlideData.DEFAULT_BG_COLOR;
            return new Stroke(bg, areaEraserWidth, Stroke.TYPE_AREA_ERASER, 32);
        } else {
            return new Stroke(thinPenColor, thinPenWidth, Stroke.TYPE_THIN_PEN, 32);
        }
    }

    private void eraseStrokesAt(float vx, float vy, float radius) {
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
            redrawAllToBacking();
            invalidate();
        }
    }

    private void redrawAllToBacking() {
        if (backingCanvas == null) return;
        synchronized (strokeLock) {
            if (currentSlide == null) return;
            backingCanvas.save();
            backingCanvas.scale(bitmapScaleX, bitmapScaleY);
            backingCanvas.drawColor(currentSlide.backgroundColor);

            if (currentSlide.gridEnabled) {
                float step = 60f;
                for (float x = step; x < PdfExporter.VIRTUAL_W; x += step) {
                    backingCanvas.drawLine(x, 0f, x, PdfExporter.VIRTUAL_H, gridPaint);
                }
                for (float y = step; y < PdfExporter.VIRTUAL_H; y += step) {
                    backingCanvas.drawLine(0f, y, PdfExporter.VIRTUAL_W, y, gridPaint);
                }
            }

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
        if (st.type == Stroke.TYPE_AREA_ERASER) {
            int bg = currentSlide != null ? currentSlide.backgroundColor : SlideData.DEFAULT_BG_COLOR;
            paint.setColor(bg);
            paint.setAlpha(255);
        } else if (st.type == Stroke.TYPE_THICK_PEN) {
            paint.setColor(st.color);
            paint.setAlpha(215);
        } else {
            paint.setColor(st.color);
            paint.setAlpha(255);
        }
        paint.setStrokeWidth(st.width);
    }

    private void invalidateVirtualPoint(float vx, float vy, float strokeW) {
        dirtyVirtual.set(vx, vy, vx, vy);
        invalidateVirtualRect(dirtyVirtual, strokeW);
    }

    private void invalidateVirtualRect(RectF vr, float strokeW) {
        float pad = strokeW + 12f;
        int left = (int) Math.floor((vr.left - pad) / scaleToVirtualX);
        int top = (int) Math.floor((vr.top - pad) / scaleToVirtualY);
        int right = (int) Math.ceil((vr.right + pad) / scaleToVirtualX);
        int bottom = (int) Math.ceil((vr.bottom + pad) / scaleToVirtualY);
        invalidate(left, top, right, bottom);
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

    public void releaseBitmap() {
        if (backingBitmap != null && !backingBitmap.isRecycled()) {
            backingBitmap.recycle();
            backingBitmap = null;
            backingCanvas = null;
        }
    }
}
