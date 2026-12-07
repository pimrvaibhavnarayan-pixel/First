package com.classroom.liteboard;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.export.PdfExporter;
import com.classroom.liteboard.model.CanvasPattern;
import com.classroom.liteboard.model.SlideData;
import com.classroom.liteboard.schedule.PeriodSchedule;
import com.classroom.liteboard.storage.ExportLogDb;
import com.classroom.liteboard.storage.SlideRepository;
import com.classroom.liteboard.ui.ToolbarPopupHelper;
import com.classroom.liteboard.ui.WhiteboardView;
import com.classroom.liteboard.upload.UploadConfig;
import com.classroom.liteboard.upload.UploadQueueManager;
import com.classroom.liteboard.util.AppPrefs;
import com.classroom.liteboard.util.CrashGuard;
import com.classroom.liteboard.util.DailyFileLogger;
import java.util.ArrayList;
import java.util.List;

/**
 * LiteBoard_Final_2 (LiteBoard.apk)
 *
 * Updates in LiteBoard_Final_2:
 * 1. "Quit Safely" flushes all session pages to persistent period/subject storage, resets active
 *    UI session state so reopening starts at a single blank slide (1/1, PLAIN), and appends any
 *    new pages created in the continuing period in chronological order for PDF bundling.
 * 2. One-time per-slide GRAPH pattern (plus PLAIN, RULED, DOT_GRID) rendered procedurally
 *    with zero Bitmaps/BitmapShaders; locks pan/zoom on GRAPH slides and re-enables on '+'
 *    or non-graph slides while keeping existing background persistence unchanged.
 */
public final class MainActivity extends Activity implements ExportCoordinator.ActiveSlideProvider {
    private static final int REQ_STORAGE = 1001;
    private static final String TEACHER_PIN = "1422";
    private static final int PERIODIC_STROKE_THRESHOLD = 15;
    private static final long PERIODIC_SAVE_INTERVAL_MS = 270_000L; // 4.5 minutes

    private WhiteboardView boardView;
    private SlideRepository slideRepo;
    private List<SlideRepository.SlideMeta> slideMetaList;
    private int currentSlideIndex = 0;

    private LinearLayout centerToolbar;
    private LinearLayout rightToolbar;
    private ImageButton btnMenu, btnToggleBar, btnSaveFloppy;
    private ImageButton btnBg, btnThinPen, btnThickPen, btnEraser, btnHandMode, btnUndo, btnRedo, btnClear;
    private ImageButton btnAddSlide, btnPrevSlide, btnNextSlide;
    private TextView txtPageCounter;
    private boolean toolbarExpanded = true;
    private boolean quittingSafely = false;
    private PopupWindow activePopup;
    private AlertDialog activeDialog;

    private ConnectivityManager.NetworkCallback networkCallback;

    private final Handler periodicHandler = new Handler(Looper.getMainLooper());
    private boolean periodicTimerActive = false;
    private final Runnable periodicSaveRunnable = new Runnable() {
        @Override
        public void run() {
            if (!periodicTimerActive) return;
            SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
            if (snap != null && !snap.isFinalized && snap.hasVisibleInk()
                    && snap.userStrokeCounter > PERIODIC_STROKE_THRESHOLD) {
                slideRepo.saveSlideAsync(snap, true);
            }
            periodicHandler.postDelayed(this, PERIODIC_SAVE_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        slideRepo = SlideRepository.getInstance(this);
        buildUi();
        restorePreferences();
        enterImmersiveMode();
        requestStoragePermissionIfNeeded();
        loadOrCreateSession();

        ExportCoordinator.setActiveSlideProvider(this);
        ExportCoordinator.startSilentBackgroundMonitor(this);
        registerNetworkRetryCallback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersiveMode();
        ExportCoordinator.setActiveSlideProvider(this);
        ExportCoordinator.startSilentBackgroundMonitor(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPeriodicTimer();
        dismissActivePopup();
        if (!quittingSafely) {
            SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
            if (snap != null && snap.hasVisibleInk()) {
                slideRepo.saveSlideAsync(snap, !snap.isFinalized);
            }
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && boardView != null) {
            boardView.trimHistoryForLowMemory();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (boardView != null) {
            boardView.trimHistoryForLowMemory();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopPeriodicTimer();
        ExportCoordinator.setActiveSlideProvider(null);
        unregisterNetworkRetryCallback();
        dismissActivePopup();
        dismissActiveDialog();
        if (!quittingSafely) {
            SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
            if (snap != null && snap.hasVisibleInk()) {
                slideRepo.saveSlideAsync(snap, !snap.isFinalized);
                slideRepo.flushPendingIoBlocking(1500L);
            }
        }
        if (boardView != null) {
            boardView.releaseBitmap();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterImmersiveMode();
        }
    }

    @Override
    public SlideData snapshotLiveSlide() {
        return boardView != null ? boardView.snapshotCurrentSlide() : null;
    }

    private void restorePreferences() {
        boardView.setThinPen(AppPrefs.getThinColor(this), AppPrefs.getThinWidth(this));
        boardView.setThickPen(AppPrefs.getThickColor(this), AppPrefs.getThickWidth(this));
        boardView.setEraserSize(AppPrefs.getEraserSize(this));
        boolean multi = AppPrefs.isMultiFingerMode(this);
        boardView.setMultiFingerMode(multi);
        refreshHandModeIcon();
    }

    private void buildUi() {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(SlideData.DEFAULT_BG_COLOR);

        boardView = new WhiteboardView(this);
        boardView.setOnCanvasChangedListener(new WhiteboardView.OnCanvasChangedListener() {
            @Override
            public void onUndoRedoStateChanged(final boolean canUndo, final boolean canRedo) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (btnUndo != null) btnUndo.setAlpha(canUndo ? 1.0f : 0.42f);
                        if (btnRedo != null) btnRedo.setAlpha(canRedo ? 1.0f : 0.42f);
                    }
                });
            }

            @Override
            public void onStrokeCommitted(final int totalUserStrokesOnSlide, final boolean reachedChunkBoundary) {
                handlePostStrokeSaveRules(totalUserStrokesOnSlide, reachedChunkBoundary);
            }
        });
        root.addView(boardView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout leftCluster = new LinearLayout(this);
        leftCluster.setOrientation(LinearLayout.HORIZONTAL);
        leftCluster.setGravity(Gravity.CENTER_VERTICAL);
        btnMenu = makeRoundBtn(dp, 40, R.drawable.ic_menu, "Menu");
        btnToggleBar = makeRoundBtn(dp, 40, R.drawable.ic_chevron_down, "Hide toolbar");
        btnSaveFloppy = makeRoundBtn(dp, 40, R.drawable.ic_save_floppy, "Save slide now");
        leftCluster.addView(btnMenu);
        leftCluster.addView(btnToggleBar);
        leftCluster.addView(btnSaveFloppy);

        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        leftLp.setMargins(14 * dp, 0, 0, 12 * dp);
        root.addView(leftCluster, leftLp);

        centerToolbar = new LinearLayout(this);
        centerToolbar.setOrientation(LinearLayout.HORIZONTAL);
        centerToolbar.setGravity(Gravity.CENTER_VERTICAL);

        btnBg = makeRoundBtn(dp, 46, R.drawable.ic_bg_bucket, "Background");
        btnThinPen = makeRoundBtn(dp, 46, R.drawable.ic_pen_thin, "Thin pen");
        btnThickPen = makeRoundBtn(dp, 46, R.drawable.ic_pen_thick, "Thick pen");
        btnEraser = makeRoundBtn(dp, 46, R.drawable.ic_eraser, "Eraser");
        btnHandMode = makeRoundBtn(dp, 46, R.drawable.ic_hand_one, "Writing mode");
        btnUndo = makeRoundBtn(dp, 46, R.drawable.ic_undo, "Undo");
        btnRedo = makeRoundBtn(dp, 46, R.drawable.ic_redo, "Redo");
        btnClear = makeRoundBtn(dp, 46, R.drawable.ic_clear, "Clear page");

        centerToolbar.addView(btnBg);
        centerToolbar.addView(btnThinPen);
        centerToolbar.addView(btnThickPen);
        centerToolbar.addView(btnEraser);
        centerToolbar.addView(btnHandMode);
        centerToolbar.addView(btnUndo);
        centerToolbar.addView(btnRedo);
        centerToolbar.addView(btnClear);

        FrameLayout.LayoutParams centerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        centerLp.setMargins(0, 0, 0, 10 * dp);
        root.addView(centerToolbar, centerLp);

        rightToolbar = new LinearLayout(this);
        rightToolbar.setOrientation(LinearLayout.HORIZONTAL);
        rightToolbar.setGravity(Gravity.CENTER_VERTICAL);

        btnAddSlide = makeRoundBtn(dp, 42, R.drawable.ic_plus, "New slide");
        rightToolbar.addView(btnAddSlide);

        LinearLayout pagePill = new LinearLayout(this);
        pagePill.setOrientation(LinearLayout.HORIZONTAL);
        pagePill.setGravity(Gravity.CENTER_VERTICAL);
        pagePill.setBackgroundResource(R.drawable.bg_pill_dark);
        pagePill.setPadding(4 * dp, 2 * dp, 4 * dp, 2 * dp);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, 40 * dp);
        pillLp.setMargins(10 * dp, 0, 0, 0);

        btnPrevSlide = makeFlatIconBtn(dp, 34, R.drawable.ic_prev, "Previous slide");
        txtPageCounter = new TextView(this);
        txtPageCounter.setText("1/1");
        txtPageCounter.setTextColor(Color.WHITE);
        txtPageCounter.setTextSize(14f);
        txtPageCounter.setGravity(Gravity.CENTER);
        txtPageCounter.setMinWidth(44 * dp);
        btnNextSlide = makeFlatIconBtn(dp, 34, R.drawable.ic_next, "Next slide");

        pagePill.addView(btnPrevSlide);
        pagePill.addView(txtPageCounter);
        pagePill.addView(btnNextSlide);
        rightToolbar.addView(pagePill, pillLp);

        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        rightLp.setMargins(0, 0, 14 * dp, 12 * dp);
        root.addView(rightToolbar, rightLp);

        setContentView(root);
        wireClicks();
        refreshToolHighlights();
    }

    private void wireClicks() {
        btnMenu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissActivePopup();
                activePopup = ToolbarPopupHelper.showMenuPopup(MainActivity.this, btnMenu,
                        new ToolbarPopupHelper.OnMenuAction() {
                            @Override public void onExportSettings() { showPinPromptForExportSettings(); }
                            @Override public void onQuit() { quitSafelyAndResetSession(); }
                        });
            }
        });

        btnToggleBar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toolbarExpanded = !toolbarExpanded;
                int vis = toolbarExpanded ? View.VISIBLE : View.GONE;
                centerToolbar.setVisibility(vis);
                rightToolbar.setVisibility(vis);
                btnSaveFloppy.setVisibility(vis);
                btnToggleBar.setImageResource(toolbarExpanded ? R.drawable.ic_chevron_down : R.drawable.ic_chevron_up);
            }
        });

        btnSaveFloppy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap == null || !snap.hasVisibleInk()) {
                    Toast.makeText(MainActivity.this, "Nothing to save on blank slide", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!snap.isFinalized && PeriodSchedule.isNoSaveNow(MainActivity.this, System.currentTimeMillis())) {
                    Toast.makeText(MainActivity.this, "NO SAVES break active", Toast.LENGTH_SHORT).show();
                    return;
                }
                boolean replaceTs = !snap.isFinalized;
                slideRepo.saveSlideAsync(snap, replaceTs);
                restartPeriodicTimer();
                Toast.makeText(MainActivity.this, "Slide saved", Toast.LENGTH_SHORT).show();
            }
        });

        btnBg.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissActivePopup();
                SlideData s = boardView.getCurrentSlide();
                if (s == null) return;
                activePopup = ToolbarPopupHelper.showBackgroundPopup(
                        MainActivity.this, btnBg, s.backgroundColor, s.gridEnabled, s.pattern,
                        new ToolbarPopupHelper.OnBackgroundSelected() {
                            @Override
                            public void onSelected(int color, boolean gridEnabled, CanvasPattern pattern) {
                                boardView.setBackgroundStyle(color, gridEnabled, pattern);
                                AppPrefs.saveGridEnabled(MainActivity.this, gridEnabled);
                                if (pattern == CanvasPattern.GRAPH) {
                                    // Lock pan/zoom & sync hand icon to 1-finger mode on static graph
                                    boardView.setMultiFingerMode(false);
                                }
                                refreshHandModeIcon();

                                SlideData cur = boardView.snapshotCurrentSlide();
                                if (cur != null && cur.isFinalized && cur.hasVisibleInk()) {
                                    slideRepo.saveSlideAsync(cur, false);
                                }
                            }
                        });
            }
        });

        btnThinPen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean wasActive = boardView.getActiveTool() == WhiteboardView.TOOL_THIN_PEN;
                boardView.setActiveTool(WhiteboardView.TOOL_THIN_PEN);
                refreshToolHighlights();
                if (wasActive) {
                    openPenPopup(false, btnThinPen);
                }
            }
        });

        btnThickPen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean wasActive = boardView.getActiveTool() == WhiteboardView.TOOL_THICK_PEN;
                boardView.setActiveTool(WhiteboardView.TOOL_THICK_PEN);
                refreshToolHighlights();
                if (wasActive) {
                    openPenPopup(true, btnThickPen);
                }
            }
        });

        btnEraser.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = boardView.getActiveTool();
                boolean wasEraser = (cur == WhiteboardView.TOOL_STROKE_ERASER || cur == WhiteboardView.TOOL_AREA_ERASER);
                if (!wasEraser) {
                    boolean prefStroke = AppPrefs.isEraserStrokeMode(MainActivity.this);
                    boardView.setActiveTool(prefStroke ? WhiteboardView.TOOL_STROKE_ERASER : WhiteboardView.TOOL_AREA_ERASER);
                    refreshToolHighlights();
                } else {
                    dismissActivePopup();
                    activePopup = ToolbarPopupHelper.showEraserPopup(
                            MainActivity.this, btnEraser,
                            cur == WhiteboardView.TOOL_STROKE_ERASER,
                            boardView.getEraserSize(),
                            new ToolbarPopupHelper.OnEraserChanged() {
                                @Override
                                public void onEraserChanged(boolean strokeMode, float size) {
                                    boardView.setActiveTool(strokeMode
                                            ? WhiteboardView.TOOL_STROKE_ERASER
                                            : WhiteboardView.TOOL_AREA_ERASER);
                                    boardView.setEraserSize(size);
                                    AppPrefs.saveEraser(MainActivity.this, strokeMode, size);
                                    refreshToolHighlights();
                                }
                            });
                }
            }
        });

        btnHandMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (boardView.isGraphLocked()) {
                    Toast.makeText(MainActivity.this, "Pan & zoom locked on static Graph slide", Toast.LENGTH_SHORT).show();
                    return;
                }
                boolean nextMulti = !boardView.isMultiFingerMode();
                boardView.setMultiFingerMode(nextMulti);
                AppPrefs.saveMultiFingerMode(MainActivity.this, nextMulti);
                refreshHandModeIcon();
                Toast.makeText(MainActivity.this,
                        nextMulti ? "3-Finger Writing Mode (Zoom/Pan off)" : "1-Finger Mode (Pinch-Zoom & Pan on)",
                        Toast.LENGTH_SHORT).show();
            }
        });

        btnHandMode.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                boardView.resetZoomAndPan();
                Toast.makeText(MainActivity.this, "View zoom reset to 100%", Toast.LENGTH_SHORT).show();
                return true;
            }
        });

        btnUndo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { boardView.undo(); }
        });

        btnRedo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { boardView.redo(); }
        });

        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap == null || !snap.hasVisibleInk()) {
                    return;
                }
                showSafeDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Clear this slide?")
                        .setMessage("Canvas will clear (Undo still works). Your notes stay backed up and included in the period PDF.")
                        .setPositiveButton("Clear", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int w) {
                                SlideData preClear = boardView.snapshotCurrentSlide();
                                if (preClear != null && preClear.hasVisibleInk()) {
                                    slideRepo.saveDeletedSnapshotAsync(preClear);
                                }
                                stopPeriodicTimer();
                                boardView.clearPageVisualOnly();
                            }
                        })
                        .setNegativeButton("Cancel", null));
            }
        });

        btnAddSlide.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                advanceToFreshSlide();
            }
        });

        btnPrevSlide.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (currentSlideIndex > 0) {
                    switchToSlide(currentSlideIndex - 1);
                }
            }
        });

        btnNextSlide.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (slideMetaList != null && currentSlideIndex < slideMetaList.size() - 1) {
                    switchToSlide(currentSlideIndex + 1);
                }
            }
        });
    }

    /**
     * "Quit Safely":
     * 1) Commits/saves current session slide to its period/subject folder.
     * 2) Clears active UI session state & resets counter to 1/1 (PLAIN) for next launch,
     *    while keeping all saved .slb files in the period folder intact for chronological PDF bundling.
     */
    private void quitSafelyAndResetSession() {
        quittingSafely = true;
        stopPeriodicTimer();
        dismissActivePopup();

        SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
        if (snap != null && snap.hasVisibleInk()) {
            slideRepo.saveSlideBlocking(snap, !snap.isFinalized);
        }
        slideRepo.flushPendingIoBlocking(1500L);
        slideRepo.clearActiveSessionUiState();

        // Reset active UI workspace to single blank slide 1/1 with PLAIN pattern
        SlideData blank = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR,
                AppPrefs.isGridEnabled(this), CanvasPattern.PLAIN);
        slideMetaList = slideRepo.listAllMeta();
        currentSlideIndex = 0;
        boardView.setSlide(blank);
        updatePageCounter();

        finish();
    }

    private void handlePostStrokeSaveRules(int totalUserStrokesOnSlide, boolean reachedChunkBoundary) {
        SlideData cur = boardView.getCurrentSlide();
        if (cur == null) return;

        if (cur.isFinalized) {
            SlideData snap = boardView.snapshotCurrentSlide();
            if (snap != null && snap.hasVisibleInk()) {
                slideRepo.saveSlideAsync(snap, false);
            }
            return;
        }

        if (reachedChunkBoundary) {
            SlideData snap = boardView.snapshotCurrentSlide();
            if (snap != null && snap.hasVisibleInk()) {
                slideRepo.saveSlideAsync(snap, true);
            }
        }

        if (totalUserStrokesOnSlide > PERIODIC_STROKE_THRESHOLD && !periodicTimerActive) {
            if (!reachedChunkBoundary) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap != null && snap.hasVisibleInk()) {
                    slideRepo.saveSlideAsync(snap, true);
                }
            }
            startPeriodicTimer();
        }
    }

    private void startPeriodicTimer() {
        periodicTimerActive = true;
        periodicHandler.removeCallbacks(periodicSaveRunnable);
        periodicHandler.postDelayed(periodicSaveRunnable, PERIODIC_SAVE_INTERVAL_MS);
    }

    private void restartPeriodicTimer() {
        SlideData cur = boardView != null ? boardView.getCurrentSlide() : null;
        if (cur != null && !cur.isFinalized) {
            startPeriodicTimer();
        }
    }

    private void stopPeriodicTimer() {
        periodicTimerActive = false;
        periodicHandler.removeCallbacks(periodicSaveRunnable);
    }

    private void openPenPopup(boolean thick, View anchor) {
        dismissActivePopup();
        activePopup = ToolbarPopupHelper.showPenPopup(
                this, anchor, thick,
                boardView.getThinPenColor(), boardView.getThinPenWidth(),
                boardView.getThickPenColor(), boardView.getThickPenWidth(),
                new ToolbarPopupHelper.OnPenChanged() {
                    @Override
                    public void onPenChanged(boolean isThick, int color, float width) {
                        if (isThick) {
                            boardView.setThickPen(color, width);
                            boardView.setActiveTool(WhiteboardView.TOOL_THICK_PEN);
                            AppPrefs.saveThickPen(MainActivity.this, color, width);
                        } else {
                            boardView.setThinPen(color, width);
                            boardView.setActiveTool(WhiteboardView.TOOL_THIN_PEN);
                            AppPrefs.saveThinPen(MainActivity.this, color, width);
                        }
                        refreshToolHighlights();
                    }
                });
    }

    private void loadOrCreateSession() {
        slideMetaList = slideRepo.listAllMeta();
        boolean prefGrid = AppPrefs.isGridEnabled(this);
        if (slideMetaList.isEmpty()) {
            SlideData first = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, prefGrid, CanvasPattern.PLAIN);
            slideMetaList = slideRepo.listAllMeta();
            currentSlideIndex = 0;
            boardView.setSlide(first);
        } else {
            currentSlideIndex = slideMetaList.size() - 1;
            SlideData last = slideRepo.loadSlide(slideMetaList.get(currentSlideIndex).slideId);
            if (last == null) {
                last = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, prefGrid, CanvasPattern.PLAIN);
                slideMetaList = slideRepo.listAllMeta();
                currentSlideIndex = slideMetaList.size() - 1;
            }
            boardView.setSlide(last);
        }
        refreshHandModeIcon();
        updatePageCounter();
    }

    /**
     * '+' New Slide:
     * - Finalizes current slide (saving to active period folder if inked).
     * - Carries current background color, but resets one-time GRAPH mode back to PLAIN
     *   and re-enables pan/zoom + saved multi-finger preference on the new slide.
     */
    private void advanceToFreshSlide() {
        stopPeriodicTimer();
        SlideData prevSnap = boardView.snapshotCurrentSlide();
        int bg = prevSnap != null ? prevSnap.backgroundColor : SlideData.DEFAULT_BG_COLOR;
        boolean grid = prevSnap != null ? prevSnap.gridEnabled : AppPrefs.isGridEnabled(this);
        CanvasPattern nextPat = CanvasPattern.PLAIN;
        if (prevSnap != null && prevSnap.pattern != null && prevSnap.pattern != CanvasPattern.GRAPH) {
            nextPat = prevSnap.pattern;
        }

        if (prevSnap != null && prevSnap.hasVisibleInk()) {
            boolean replaceTs = !prevSnap.isFinalized;
            prevSnap.isFinalized = true;
            slideRepo.saveSlideAsync(prevSnap, replaceTs);
        }

        SlideData next = slideRepo.createNewSlide(bg, grid, nextPat);
        slideMetaList = slideRepo.listAllMeta();
        currentSlideIndex = slideMetaList.size() - 1;
        boardView.setSlide(next);
        boardView.setMultiFingerMode(AppPrefs.isMultiFingerMode(this));
        refreshHandModeIcon();
        updatePageCounter();
    }

    private void switchToSlide(int targetIndex) {
        if (slideMetaList == null || targetIndex < 0 || targetIndex >= slideMetaList.size()) return;
        stopPeriodicTimer();
        SlideData prevSnap = boardView.snapshotCurrentSlide();
        if (prevSnap != null && prevSnap.hasVisibleInk()) {
            boolean replaceTs = !prevSnap.isFinalized;
            prevSnap.isFinalized = true;
            slideRepo.saveSlideAsync(prevSnap, replaceTs);
        }
        currentSlideIndex = targetIndex;
        SlideData target = slideRepo.loadSlide(slideMetaList.get(targetIndex).slideId);
        if (target != null) {
            boardView.setSlide(target);
            if (target.isStaticGraph()) {
                boardView.setMultiFingerMode(false);
            } else {
                boardView.setMultiFingerMode(AppPrefs.isMultiFingerMode(this));
            }
        }
        refreshHandModeIcon();
        updatePageCounter();
    }

    private void updatePageCounter() {
        int total = slideMetaList != null ? slideMetaList.size() : 1;
        int cur = Math.min(total, currentSlideIndex + 1);
        txtPageCounter.setText(cur + "/" + total);
        btnPrevSlide.setAlpha(cur > 1 ? 1.0f : 0.35f);
        btnNextSlide.setAlpha(cur < total ? 1.0f : 0.35f);
    }

    private void refreshToolHighlights() {
        int t = boardView.getActiveTool();
        btnThinPen.setBackgroundResource(t == WhiteboardView.TOOL_THIN_PEN
                ? R.drawable.bg_circle_btn_active : R.drawable.bg_circle_btn);
        btnThickPen.setBackgroundResource(t == WhiteboardView.TOOL_THICK_PEN
                ? R.drawable.bg_circle_btn_active : R.drawable.bg_circle_btn);
        btnEraser.setBackgroundResource((t == WhiteboardView.TOOL_STROKE_ERASER || t == WhiteboardView.TOOL_AREA_ERASER)
                ? R.drawable.bg_circle_btn_active : R.drawable.bg_circle_btn);
    }

    private void refreshHandModeIcon() {
        boolean graphLocked = boardView != null && boardView.isGraphLocked();
        boolean multi = !graphLocked && boardView != null && boardView.isMultiFingerMode();
        btnHandMode.setImageResource(multi ? R.drawable.ic_hand_multi : R.drawable.ic_hand_one);
        btnHandMode.setBackgroundResource(multi ? R.drawable.bg_circle_btn_active : R.drawable.bg_circle_btn);
        btnHandMode.setAlpha(graphLocked ? 0.38f : 1.0f);
    }

    // ---------------------------------------------------------
    // PIN-Protected Teacher Export Settings (PIN: 1422)
    // ---------------------------------------------------------
    private void showPinPromptForExportSettings() {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(20 * dp, 12 * dp, 20 * dp, 4 * dp);

        final EditText etPin = new EditText(this);
        etPin.setHint("Enter Teacher PIN");
        etPin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        box.addView(etPin);

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Export settings")
                .setView(box)
                .setPositiveButton("Unlock", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String entered = etPin.getText().toString().trim();
                        if (TEACHER_PIN.equals(entered)) {
                            showTeacherExportHub();
                        } else {
                            Toast.makeText(MainActivity.this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showTeacherExportHub() {
        int pending = ExportLogDb.getInstance(this).countPending();
        String net = UploadQueueManager.isOnline(this) ? "Online" : "Offline";
        String activeDesc = PeriodSchedule.describeCurrentAndNext(this, System.currentTimeMillis());

        final String[] options = {
                "Export PDF now",
                "Edit Mon–Fri IST timetable (+ Add / Rename periods)",
                "Google Drive bridge setup",
                "Retry pending uploads (" + pending + " queued, " + net + ")",
                "Storage & daily .txt log paths"
        };

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Teacher Settings — " + activeDesc)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        switch (which) {
                            case 0:
                                triggerManualExport();
                                break;
                            case 1:
                                showChooseDayForTimetableEditor();
                                break;
                            case 2:
                                showUploadBridgeDialog();
                                break;
                            case 3:
                                ExportLogDb.getInstance(MainActivity.this).promoteLocalAndFailedToPending();
                                ExportCoordinator.triggerSilentCheckNow(MainActivity.this);
                                Toast.makeText(MainActivity.this, "Upload queue triggered", Toast.LENGTH_SHORT).show();
                                break;
                            case 4:
                                showStorageInfoDialog();
                                break;
                        }
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void showChooseDayForTimetableEditor() {
        final String[] days = {"Monday (MON)", "Tuesday (TUE)", "Wednesday (WED)", "Thursday (THU)", "Friday (FRI)"};
        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Select Weekday to Edit (IST)")
                .setItems(days, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int dayIdx) {
                        showDayPeriodsDialog(dayIdx);
                    }
                })
                .setNeutralButton("Reset Default", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        PeriodSchedule.resetToDefaultTimetable(MainActivity.this);
                        slideRepo.ensureSubjectFoldersExist();
                        Toast.makeText(MainActivity.this, "Default generic timetable restored", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showTeacherExportHub(); }
                }));
    }

    private void showDayPeriodsDialog(final int dayIndex) {
        final List<PeriodSchedule.Slot> daySlots = PeriodSchedule.getSlotsForDay(this, dayIndex);
        String[] labels = new String[daySlots.size() + 1];
        for (int i = 0; i < daySlots.size(); i++) {
            PeriodSchedule.Slot s = daySlots.get(i);
            String tag = s.noSave ? "[NO SAVES]" : ("[" + s.subjectFolder + "]");
            labels[i] = (i + 1) + ". " + s.name + "  ("
                    + PeriodSchedule.formatMinutes24h(s.startMin) + "–"
                    + PeriodSchedule.formatMinutes24h(s.endMin) + ")  " + tag;
        }
        labels[daySlots.size()] = "+ Add Period after last slot";

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle(PeriodSchedule.DAY_NAMES[dayIndex] + " Periods (Tap to edit or + Add)")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == daySlots.size()) {
                            int defaultStart = daySlots.isEmpty() ? 9 * 60 + 30 : daySlots.get(daySlots.size() - 1).endMin;
                            int defaultEnd = Math.min(23 * 60 + 30, defaultStart + 50);
                            PeriodSchedule.Slot added = new PeriodSchedule.Slot(
                                    dayIndex, "Period " + (daySlots.size() + 1),
                                    "Period " + (daySlots.size() + 1),
                                    defaultStart, defaultEnd, false);
                            showEditSinglePeriodDialog(dayIndex, -1, added);
                        } else {
                            showEditSinglePeriodDialog(dayIndex, which, daySlots.get(which));
                        }
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showChooseDayForTimetableEditor(); }
                }));
    }

    private void showEditSinglePeriodDialog(final int dayIndex, final int slotPosInDay,
                                            final PeriodSchedule.Slot initial) {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(18 * dp, 10 * dp, 18 * dp, 6 * dp);

        final EditText etName = new EditText(this);
        etName.setHint("Period Name (e.g., Subject 1, Physics, Extra Class)");
        etName.setText(initial.name);
        box.addView(etName);

        final EditText etFolder = new EditText(this);
        etFolder.setHint("Subject Folder (optional; defaults to Period Name)");
        etFolder.setText(initial.noSave ? "" : initial.subjectFolder);
        box.addView(etFolder);

        final EditText etStart = new EditText(this);
        etStart.setHint("Start Time HH:MM (24-hr IST, e.g. 09:30)");
        etStart.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        etStart.setText(PeriodSchedule.formatMinutes24h(initial.startMin));
        box.addView(etStart);

        final EditText etEnd = new EditText(this);
        etEnd.setHint("End Time HH:MM (24-hr IST, e.g. 10:30)");
        etEnd.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        etEnd.setText(PeriodSchedule.formatMinutes24h(initial.endMin));
        box.addView(etEnd);

        final CheckBox cbNoSave = new CheckBox(this);
        cbNoSave.setText("NO SAVES break (skip live saves; background uploads still run)");
        cbNoSave.setChecked(initial.noSave);
        box.addView(cbNoSave);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(slotPosInDay < 0 ? ("Add Period to " + PeriodSchedule.DAY_NAMES[dayIndex])
                        : ("Edit Period (" + PeriodSchedule.DAY_NAMES[dayIndex] + ")"))
                .setView(box)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String name = etName.getText().toString().trim();
                        if (name.isEmpty()) name = "Period";
                        String folder = etFolder.getText().toString().trim();
                        if (folder.isEmpty()) folder = name;
                        int startMin = PeriodSchedule.parseHHMM(etStart.getText().toString());
                        int endMin = PeriodSchedule.parseHHMM(etEnd.getText().toString());
                        boolean noSave = cbNoSave.isChecked();

                        if (startMin < 0 || endMin <= startMin || endMin > 24 * 60) {
                            Toast.makeText(MainActivity.this, "Invalid HH:MM range (End must be after Start)", Toast.LENGTH_LONG).show();
                            return;
                        }

                        List<PeriodSchedule.Slot> all = PeriodSchedule.loadTimetable(MainActivity.this);
                        List<PeriodSchedule.Slot> updatedAll = new ArrayList<>();
                        int seenInDay = 0;
                        for (int i = 0; i < all.size(); i++) {
                            PeriodSchedule.Slot cur = all.get(i);
                            if (cur.dayIndex == dayIndex) {
                                if (slotPosInDay == seenInDay) {
                                    updatedAll.add(new PeriodSchedule.Slot(dayIndex, name, noSave ? "" : folder, startMin, endMin, noSave));
                                } else {
                                    updatedAll.add(cur);
                                }
                                seenInDay++;
                            } else {
                                updatedAll.add(cur);
                            }
                        }
                        if (slotPosInDay < 0) {
                            updatedAll.add(new PeriodSchedule.Slot(dayIndex, name, noSave ? "" : folder, startMin, endMin, noSave));
                        }
                        PeriodSchedule.saveTimetable(MainActivity.this, updatedAll);
                        slideRepo.ensureSubjectFoldersExist();
                        DailyFileLogger.logAsync(MainActivity.this, "Schedule", "-", "TIMETABLE_SAVED", PeriodSchedule.DAY_NAMES[dayIndex]);
                        Toast.makeText(MainActivity.this, "Timetable updated", Toast.LENGTH_SHORT).show();
                        showDayPeriodsDialog(dayIndex);
                    }
                })
                .setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showDayPeriodsDialog(dayIndex); }
                });

        if (slotPosInDay >= 0) {
            builder.setNeutralButton("Delete", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int w) {
                    List<PeriodSchedule.Slot> all = PeriodSchedule.loadTimetable(MainActivity.this);
                    List<PeriodSchedule.Slot> updatedAll = new ArrayList<>();
                    int seenInDay = 0;
                    for (int i = 0; i < all.size(); i++) {
                        PeriodSchedule.Slot cur = all.get(i);
                        if (cur.dayIndex == dayIndex) {
                            if (slotPosInDay != seenInDay) {
                                updatedAll.add(cur);
                            }
                            seenInDay++;
                        } else {
                            updatedAll.add(cur);
                        }
                    }
                    PeriodSchedule.saveTimetable(MainActivity.this, updatedAll);
                    Toast.makeText(MainActivity.this, "Period removed", Toast.LENGTH_SHORT).show();
                    showDayPeriodsDialog(dayIndex);
                }
            });
        }
        showSafeDialog(builder);
    }

    private void showStorageInfoDialog() {
        String activeDesc = PeriodSchedule.describeCurrentAndNext(this, System.currentTimeMillis());
        String msg = "Build: LiteBoard_Final_2\n"
                + activeDesc + "\n"
                + "Export Rule: Silent background bundle + Drive upload 15 min after each period ends.\n"
                + "Quit Safely flushes session pages to period storage & resets reopen canvas to 1/1.\n\n"
                + "Subject Folders:\n  "
                + slideRepo.resolveSubjectsRootDir().getAbsolutePath() + "\n\n"
                + "Final PDFs (<period>_<timestamp>.pdf):\n  "
                + PdfExporter.resolveFinalPdfsDir(this).getAbsolutePath() + "\n\n"
                + "Daily .txt Logs:\n  "
                + DailyFileLogger.getTodayLogFile(this).getAbsolutePath();

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Schedule & Protected Paths")
                .setMessage(msg)
                .setPositiveButton("OK", null));
    }

    private void showUploadBridgeDialog() {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(18 * dp, 12 * dp, 18 * dp, 4 * dp);

        TextView hint = new TextView(this);
        hint.setText("Paste your private Google Apps Script Web App URL & secret token "
                + "(leave blank for Local FinalPDFs mode).");
        hint.setTextSize(12f);
        box.addView(hint);

        final EditText etUrl = new EditText(this);
        etUrl.setHint("https://script.google.com/macros/s/.../exec");
        etUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etUrl.setText(UploadConfig.getWebhookUrl(this));
        box.addView(etUrl);

        final EditText etToken = new EditText(this);
        etToken.setHint("Secret token (matches your Apps Script)");
        etToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etToken.setText(UploadConfig.getBridgeToken(this));
        box.addView(etToken);

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Google Drive Upload Bridge")
                .setView(box)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        UploadConfig.saveBridge(MainActivity.this, etUrl.getText().toString(), etToken.getText().toString());
                        if (UploadConfig.isBridgeConfigured(MainActivity.this)) {
                            ExportLogDb.getInstance(MainActivity.this).promoteLocalAndFailedToPending();
                            ExportCoordinator.triggerSilentCheckNow(MainActivity.this);
                            Toast.makeText(MainActivity.this, "Upload bridge saved", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this, "Switched to Local FinalPDFs mode", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void triggerManualExport() {
        ExportCoordinator.runManualExportAsync(this, new ExportCoordinator.ExportCallback() {
            @Override
            public void onExportFinished(final boolean exported, final String message) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing() && !isDestroyed()) {
                            Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
    }

    private void showSafeDialog(AlertDialog.Builder builder) {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        try {
            activeDialog = builder.show();
        } catch (Throwable ignored) {
        }
    }

    private void dismissActiveDialog() {
        try {
            if (activeDialog != null && activeDialog.isShowing()) {
                activeDialog.dismiss();
            }
        } catch (Throwable ignored) {
        }
        activeDialog = null;
    }

    private ImageButton makeRoundBtn(int dp, int sizeDp, int iconRes, String desc) {
        ImageButton btn = new ImageButton(this);
        btn.setImageResource(iconRes);
        btn.setBackgroundResource(R.drawable.bg_circle_btn);
        btn.setContentDescription(desc);
        int pad = (int) (sizeDp * 0.24f * dp);
        btn.setPadding(pad, pad, pad, pad);
        btn.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sizeDp * dp, sizeDp * dp);
        int m = 5 * dp;
        lp.setMargins(m, 0, m, 0);
        btn.setLayoutParams(lp);
        return btn;
    }

    private ImageButton makeFlatIconBtn(int dp, int sizeDp, int iconRes, String desc) {
        ImageButton btn = new ImageButton(this);
        btn.setImageResource(iconRes);
        btn.setBackgroundColor(Color.TRANSPARENT);
        btn.setContentDescription(desc);
        int pad = 6 * dp;
        btn.setPadding(pad, pad, pad, pad);
        btn.setScaleType(ImageButton.ScaleType.FIT_CENTER);
        btn.setLayoutParams(new LinearLayout.LayoutParams(sizeDp * dp, sizeDp * dp));
        return btn;
    }

    private void dismissActivePopup() {
        try {
            if (activePopup != null && activePopup.isShowing()) {
                activePopup.dismiss();
            }
        } catch (Throwable ignored) {
        }
        activePopup = null;
    }

    private void enterImmersiveMode() {
        try {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            );
        } catch (Throwable ignored) {
        }
    }

    private void requestStoragePermissionIfNeeded() {
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            }, REQ_STORAGE);
        }
    }

    private void registerNetworkRetryCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    ExportCoordinator.triggerSilentCheckNow(MainActivity.this);
                }
            };
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Throwable ignored) {
        }
    }

    private void unregisterNetworkRetryCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && networkCallback != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Throwable ignored) {
        }
        networkCallback = null;
    }
}
