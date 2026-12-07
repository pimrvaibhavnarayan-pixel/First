package com.classroom.liteboard.ui;

import android.view.MotionEvent;
import com.classroom.liteboard.model.ViewportTransform;

/**
 * Clean, isolated multi-touch gesture state machine.
 *
 * Guarantees:
 * 1. Completely decoupled from CanvasStyleState — gestures NEVER mutate background color,
 *    grid toggle, or pattern.
 * 2. Two-finger pinch-zoom and directional pan work seamlessly across ALL 1-finger tools,
 *    including Area Eraser and Stroke Eraser, as well as Thin Pen and Thick Pen.
 * 3. Tracks pointers by persistent pointerId (via findPointerIndex) so lifting either finger
 *    never causes pointer index out-of-bounds or jumpy pan deltas.
 * 4. Includes a 200ms grace rollback: if finger #1 starts an erase or dot stroke and finger #2
 *    lands within 200ms for a pinch/pan, the brief accidental touch is rolled back cleanly
 *    before entering PAN_ZOOM.
 */
public final class GestureController {
    public enum Mode {
        IDLE,
        DRAW,
        ERASE,
        PAN_ZOOM,
        PALM_ERASE
    }

    public interface Host {
        boolean isEraserToolActive();
        boolean isMultiFingerWritingEnabled();
        ViewportTransform getViewportTransform();
        int getViewWidth();
        int getViewHeight();

        // Pen actions
        void onPenDown(int pointerId, float screenX, float screenY);
        void onPenPointerDown(int pointerId, float screenX, float screenY);
        void onPenMove(MotionEvent event);
        void onPenPointerUp(int pointerId, float screenX, float screenY);
        void onPenUpAll(MotionEvent event);
        void onCancelBriefPenTouches(int maxPointCount);

        // Eraser actions (Area & Stroke)
        void onEraseStart(int pointerId, float screenX, float screenY);
        void onEraseMove(MotionEvent event, int pointerId);
        void onEraseFinish(boolean commit);
        void onEraseRollback();

        // Palm erase actions
        void onPalmEraseMove(MotionEvent event);
        void onPalmEraseFinish();

        void onViewportTransformed();
    }

    private static final float PALM_TOUCH_MAJOR_THRESHOLD = 105f;
    private static final float PALM_TOUCH_MINOR_THRESHOLD = 85f;
    private static final float PALM_SIZE_THRESHOLD = 0.45f;
    private static final float PALM_CLUSTER_MAX_SPAN = 420f;
    private static final long TWO_FINGER_GRACE_MS = 200L;

    private final Host host;
    private Mode mode = Mode.IDLE;
    private long gestureStartMs = 0L;

    private int primaryPointerId = MotionEvent.INVALID_POINTER_ID;
    private int panId0 = MotionEvent.INVALID_POINTER_ID;
    private int panId1 = MotionEvent.INVALID_POINTER_ID;
    private float prevMidX = 0f;
    private float prevMidY = 0f;
    private float prevSpan = 0f;

    public GestureController(Host host) {
        this.host = host;
    }

    public Mode getMode() {
        return mode;
    }

    public void reset() {
        mode = Mode.IDLE;
        primaryPointerId = MotionEvent.INVALID_POINTER_ID;
        panId0 = MotionEvent.INVALID_POINTER_ID;
        panId1 = MotionEvent.INVALID_POINTER_ID;
        prevSpan = 0f;
    }

    public boolean onTouchEvent(MotionEvent event) {
        if (event == null) return true;
        int viewW = host.getViewWidth();
        int viewH = host.getViewHeight();
        if (viewW <= 0 || viewH <= 0) return true;

        try {
            int action = event.getActionMasked();
            int actionIndex = event.getActionIndex();
            int pointerCount = event.getPointerCount();
            if (pointerCount <= 0) return true;

            ViewportTransform vt = host.getViewportTransform();
            boolean allowPanZoom = !vt.isLocked() && !host.isMultiFingerWritingEnabled();

            // 1. Palm / hand contact overrides any mode
            if (mode != Mode.PALM_ERASE && (action == MotionEvent.ACTION_DOWN
                    || action == MotionEvent.ACTION_POINTER_DOWN
                    || action == MotionEvent.ACTION_MOVE)) {
                if (isPalmContact(event)) {
                    abortCurrentToolBeforePalm();
                    mode = Mode.PALM_ERASE;
                }
            }

            if (mode == Mode.PALM_ERASE) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    host.onPalmEraseFinish();
                    reset();
                } else {
                    host.onPalmEraseMove(event);
                }
                return true;
            }

            // 2. Two-finger Pinch-Zoom & Pan in ANY 1-finger tool (Pens AND Area/Stroke Erasers!)
            if (allowPanZoom && action == MotionEvent.ACTION_POINTER_DOWN && pointerCount == 2) {
                long elapsed = System.currentTimeMillis() - gestureStartMs;
                if (mode == Mode.DRAW) {
                    if (elapsed < TWO_FINGER_GRACE_MS) {
                        host.onCancelBriefPenTouches(8);
                    } else {
                        host.onPenUpAll(event);
                    }
                } else if (mode == Mode.ERASE) {
                    if (elapsed < TWO_FINGER_GRACE_MS) {
                        // Roll back any accidental erase from the first finger before 2nd finger landed
                        host.onEraseRollback();
                    } else {
                        host.onEraseFinish(true);
                    }
                }

                panId0 = event.getPointerId(0);
                panId1 = event.getPointerId(1);
                prevMidX = (event.getX(0) + event.getX(1)) * 0.5f;
                prevMidY = (event.getY(0) + event.getY(1)) * 0.5f;
                prevSpan = distance(event.getX(0), event.getY(0), event.getX(1), event.getY(1));
                mode = Mode.PAN_ZOOM;
                host.onViewportTransformed();
                return true;
            }

            if (mode == Mode.PAN_ZOOM) {
                handlePanZoom(event, action, viewW, viewH);
                return true;
            }

            // 3. Single-finger Eraser (Area or Stroke)
            if (host.isEraserToolActive()) {
                handleEraser(event, action);
                return true;
            }

            // 4. Pen Drawing (1-finger or 3-finger simultaneous)
            handlePen(event, action, actionIndex);
        } catch (IllegalArgumentException ignoredPointerRace) {
        }
        return true;
    }

    private void abortCurrentToolBeforePalm() {
        if (mode == Mode.DRAW) {
            host.onCancelBriefPenTouches(6);
        } else if (mode == Mode.ERASE) {
            host.onEraseRollback();
        }
    }

    private void handlePanZoom(MotionEvent event, int action, int viewW, int viewH) {
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            reset();
            return;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            if (event.getPointerCount() <= 2) {
                reset();
            }
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            int idx0 = event.findPointerIndex(panId0);
            int idx1 = event.findPointerIndex(panId1);
            if (idx0 < 0 || idx1 < 0) {
                if (event.getPointerCount() >= 2) {
                    panId0 = event.getPointerId(0);
                    panId1 = event.getPointerId(1);
                    idx0 = 0;
                    idx1 = 1;
                    prevMidX = (event.getX(0) + event.getX(1)) * 0.5f;
                    prevMidY = (event.getY(0) + event.getY(1)) * 0.5f;
                    prevSpan = distance(event.getX(0), event.getY(0), event.getX(1), event.getY(1));
                } else {
                    reset();
                }
                return;
            }

            float x0 = event.getX(idx0), y0 = event.getY(idx0);
            float x1 = event.getX(idx1), y1 = event.getY(idx1);
            float curMidX = (x0 + x1) * 0.5f;
            float curMidY = (y0 + y1) * 0.5f;
            float curSpan = distance(x0, y0, x1, y1);

            float dx = curMidX - prevMidX;
            float dy = curMidY - prevMidY;
            float factor = 1.0f;
            if (prevSpan > 24f && curSpan > 24f && Math.abs(curSpan - prevSpan) > 2.0f) {
                factor = curSpan / prevSpan;
            }

            host.getViewportTransform().panAndZoom(dx, dy, factor, curMidX, curMidY, viewW, viewH);
            prevMidX = curMidX;
            prevMidY = curMidY;
            prevSpan = curSpan;
            host.onViewportTransformed();
        }
    }

    private void handleEraser(MotionEvent event, int action) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                gestureStartMs = System.currentTimeMillis();
                primaryPointerId = event.getPointerId(0);
                mode = Mode.ERASE;
                host.onEraseStart(primaryPointerId, event.getX(0), event.getY(0));
                break;

            case MotionEvent.ACTION_MOVE:
                if (mode == Mode.ERASE) {
                    host.onEraseMove(event, primaryPointerId);
                }
                break;

            case MotionEvent.ACTION_POINTER_UP: {
                int upId = event.getPointerId(event.getActionIndex());
                if (upId == primaryPointerId && mode == Mode.ERASE) {
                    host.onEraseFinish(true);
                    reset();
                }
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mode == Mode.ERASE) {
                    host.onEraseFinish(true);
                }
                reset();
                break;
        }
    }

    private void handlePen(MotionEvent event, int action, int actionIndex) {
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                gestureStartMs = System.currentTimeMillis();
                primaryPointerId = event.getPointerId(0);
                mode = Mode.DRAW;
                host.onPenDown(primaryPointerId, event.getX(0), event.getY(0));
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (mode == Mode.DRAW && host.isMultiFingerWritingEnabled()
                        && actionIndex >= 0 && actionIndex < event.getPointerCount()) {
                    host.onPenPointerDown(event.getPointerId(actionIndex),
                            event.getX(actionIndex), event.getY(actionIndex));
                }
                break;

            case MotionEvent.ACTION_MOVE:
                if (mode == Mode.DRAW) {
                    host.onPenMove(event);
                }
                break;

            case MotionEvent.ACTION_POINTER_UP:
                if (mode == Mode.DRAW && actionIndex >= 0 && actionIndex < event.getPointerCount()) {
                    host.onPenPointerUp(event.getPointerId(actionIndex),
                            event.getX(actionIndex), event.getY(actionIndex));
                }
                break;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mode == Mode.DRAW) {
                    host.onPenUpAll(event);
                }
                reset();
                break;
        }
    }

    private boolean isPalmContact(MotionEvent event) {
        int count = event.getPointerCount();
        ViewportTransform vt = host.getViewportTransform();
        for (int i = 0; i < count; i++) {
            if (event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER) {
                return true;
            }
            if (event.getTouchMajor(i) >= PALM_TOUCH_MAJOR_THRESHOLD
                    || event.getTouchMinor(i) >= PALM_TOUCH_MINOR_THRESHOLD
                    || event.getSize(i) >= PALM_SIZE_THRESHOLD) {
                return true;
            }
        }
        if (count >= 4) {
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (int i = 0; i < count; i++) {
                float vx = vt.screenToVirtualX(event.getX(i));
                float vy = vt.screenToVirtualY(event.getY(i));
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

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
