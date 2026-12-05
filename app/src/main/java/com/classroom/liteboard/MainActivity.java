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
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.export.PdfExporter;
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
import java.util.List;

/**
 * SensesLiteBoard Milestone 1.2
 *
 * Highlights:
 * - Ink-only Square Area Eraser (visible thin transparent square outline, 3 sizes) + Stroke Eraser.
 * - 7-level Thin Pen + 4-level Thick Pen with instant SharedPreferences memory (<1 KB).
 * - 1-Finger (write + pinch-zoom + 2-finger pan) vs. 3-Finger simultaneous writing toggle.
 * - Conservative Palm/Hand Erasing across all modes (ink-only).
 * - Manual Save Floppy-Disk button (instant .slb save with timestamp + restarts 4.5-min timer).
 * - Dynamic Period-Folder saving (>15 strokes -> 4.5-min periodic save; '+' final save;
 *   editing earlier slide -> per-stroke overwrite keeping original filename/timestamp).
 * - Non-destructive Trash button: saves deleted_<timestamp>_<slideId>.slb (included in PDF).
 * - PIN 1422 protected Teacher Export Settings (manual export, editable Mon-Fri IST timetable,
 *   Drive bridge setup, manual upload retry) + daily .txt logs in protected File Manager path.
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
    private PopupWindow activePopup;
    private AlertDialog activeDialog;

    private ConnectivityManager.NetworkCallback networkCallback;

    // 4.5-minute periodic auto-save timer for new slides once >15 strokes are reached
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
        PeriodSchedule.scheduleNextAlarm(this);
        PeriodSchedule.catchUpMissedSlotIfNeeded(this);
        registerNetworkRetryCallback();
        // Resume any pending uploads that survived a full app kill
        UploadQueueManager.tryUploadPendingAsync(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersiveMode();
        ExportCoordinator.setActiveSlideProvider(this);
        PeriodSchedule.scheduleNextAlarm(this);
        ExportCoordinator.sweepJunkAsync(this);
        UploadQueueManager.tryUploadPendingAsync(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPeriodicTimer();
        dismissActivePopup();
        SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
        if (snap != null && snap.hasVisibleInk()) {
            slideRepo.saveSlideAsync(snap, !snap.isFinalized);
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
        SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
        if (snap != null && snap.hasVisibleInk()) {
            slideRepo.saveSlideBlocking(snap, !snap.isFinalized);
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
            public void onStrokeCommitted(final int totalUserStrokesOnSlide) {
                handlePostStrokeSaveRules(totalUserStrokesOnSlide);
            }
        });
        root.addView(boardView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Bottom-left cluster: 3-line Menu, Hide/Show bar, Manual Save Floppy-Disk icon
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

        // Bottom-center S-write-style toolbar + 1-finger/3-finger toggle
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

        // Bottom-right cluster: '+' new slide & '< 1/1 >' page pill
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
                            @Override public void onQuit() { finish(); }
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

        // Real Manual Save Floppy-Disk button: saves .slb instantly with timestamp & restarts 4.5-min timer
        btnSaveFloppy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap == null || !snap.hasVisibleInk()) {
                    Toast.makeText(MainActivity.this, "Nothing to save on blank slide", Toast.LENGTH_SHORT).show();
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
                        MainActivity.this, btnBg, s.backgroundColor, s.gridEnabled,
                        new ToolbarPopupHelper.OnBackgroundSelected() {
                            @Override
                            public void onSelected(int color, boolean gridEnabled) {
                                boardView.setBackgroundColorAndGrid(color, gridEnabled);
                                AppPrefs.saveGridEnabled(MainActivity.this, gridEnabled);
                                // If editing an already-finalized slide, persist background change in place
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

        // 1-Finger (Zoom/Pan) <-> 3-Finger Simultaneous Writing toggle
        btnHandMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nextMulti = !boardView.isMultiFingerMode();
                boardView.setMultiFingerMode(nextMulti);
                AppPrefs.saveMultiFingerMode(MainActivity.this, nextMulti);
                refreshHandModeIcon();
                Toast.makeText(MainActivity.this,
                        nextMulti ? "3-Finger Writing Mode (Zoom/Pan off)" : "1-Finger Mode (Pinch-Zoom & Pan on)",
                        Toast.LENGTH_SHORT).show();
            }
        });

        // Long-press hand mode resets zoom/pan cleanly to 1.0x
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

        // Careful Trash button: preserves non-empty slide as deleted_<timestamp>_<slideId>.slb
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap == null || !snap.hasVisibleInk()) {
                    return; // Never create an empty deleted file
                }
                showSafeDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Clear this slide?")
                        .setMessage("Canvas will clear (Undo still works). Your current notes remain safely backed up in the period folder.")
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

        // Core '+' workflow: finalizes previous slide with final timestamp (even if <15 strokes) & opens fresh slide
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
     * Enforces Section 8.2 & 8.3 dynamic saving rules:
     * - New slide: once >15 strokes are crossed, runs periodic save every 4.5 minutes replacing timestamped file.
     * - Earlier (finalized) slide: saves asynchronously after every stroke, keeping original filename & timestamp.
     */
    private void handlePostStrokeSaveRules(int totalUserStrokesOnSlide) {
        SlideData cur = boardView.getCurrentSlide();
        if (cur == null) return;

        if (cur.isFinalized) {
            // Rule 8.3: Editing an earlier slide -> per-stroke non-blocking overwrite, no rename
            SlideData snap = boardView.snapshotCurrentSlide();
            if (snap != null && snap.hasVisibleInk()) {
                slideRepo.saveSlideAsync(snap, false);
            }
        } else {
            // Rule 8.2: New slide -> start 4.5-min periodic save once >15 strokes crossed
            if (totalUserStrokesOnSlide > PERIODIC_STROKE_THRESHOLD && !periodicTimerActive) {
                SlideData snap = boardView.snapshotCurrentSlide();
                if (snap != null && snap.hasVisibleInk()) {
                    slideRepo.saveSlideAsync(snap, true);
                }
                startPeriodicTimer();
            }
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
            SlideData first = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, prefGrid);
            slideMetaList = slideRepo.listAllMeta();
            currentSlideIndex = 0;
            boardView.setSlide(first);
        } else {
            currentSlideIndex = slideMetaList.size() - 1;
            SlideData last = slideRepo.loadSlide(slideMetaList.get(currentSlideIndex).slideId);
            if (last == null) {
                last = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, prefGrid);
                slideMetaList = slideRepo.listAllMeta();
                currentSlideIndex = slideMetaList.size() - 1;
            }
            boardView.setSlide(last);
        }
        updatePageCounter();
    }

    private void advanceToFreshSlide() {
        stopPeriodicTimer();
        SlideData prevSnap = boardView.snapshotCurrentSlide();
        // Rule 2: Carry the teacher's selected background color to all future '+' slides
        int bg = prevSnap != null ? prevSnap.backgroundColor : SlideData.DEFAULT_BG_COLOR;
        boolean grid = prevSnap != null ? prevSnap.gridEnabled : AppPrefs.isGridEnabled(this);

        if (prevSnap != null && prevSnap.hasVisibleInk()) {
            boolean replaceTs = !prevSnap.isFinalized;
            prevSnap.isFinalized = true;
            slideRepo.saveSlideAsync(prevSnap, replaceTs);
        }

        SlideData next = slideRepo.createNewSlide(bg, grid);
        slideMetaList = slideRepo.listAllMeta();
        currentSlideIndex = slideMetaList.size() - 1;
        boardView.setSlide(next);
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
        }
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
        boolean multi = boardView != null && boardView.isMultiFingerMode();
        btnHandMode.setImageResource(multi ? R.drawable.ic_hand_multi : R.drawable.ic_hand_one);
        btnHandMode.setBackgroundResource(multi ? R.drawable.bg_circle_btn_active : R.drawable.bg_circle_btn);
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
        PeriodSchedule.NextSlot next = PeriodSchedule.computeNextSlot(this, System.currentTimeMillis());

        final String[] options = {
                "Export PDF now",
                "Edit Mon–Fri IST period times",
                "Google Drive bridge setup",
                "Retry pending uploads (" + pending + " queued, " + net + ")",
                "Storage & daily .txt log paths"
        };

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Teacher Export Settings — Next: " + next.label)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        switch (which) {
                            case 0:
                                triggerManualExport();
                                break;
                            case 1:
                                showPeriodTimetableEditor();
                                break;
                            case 2:
                                showUploadBridgeDialog();
                                break;
                            case 3:
                                ExportLogDb.getInstance(MainActivity.this).resetFailedToPending();
                                UploadQueueManager.tryUploadPendingAsync(MainActivity.this);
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

    private void showPeriodTimetableEditor() {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);
        int[] currentMins = AppPrefs.getPeriodMinutes(this);

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(18 * dp, 12 * dp, 18 * dp, 8 * dp);

        TextView hint = new TextView(this);
        hint.setText("Set Mon–Fri IST end times in 24-hour HH:MM format (strictly increasing). "
                + "Slides after Period 5 auto-save to otherTeacherJunk.");
        hint.setTextSize(12f);
        box.addView(hint);

        final EditText[] inputs = new EditText[5];
        for (int i = 0; i < 5; i++) {
            TextView lbl = new TextView(this);
            lbl.setText("Period " + (i + 1) + " end time (currently " + PeriodSchedule.formatMinutes12h(currentMins[i]) + "):");
            lbl.setTextSize(13f);
            lbl.setPadding(0, 8 * dp, 0, 2 * dp);
            box.addView(lbl);

            EditText et = new EditText(this);
            et.setHint("HH:MM (e.g. 10:35)");
            et.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
            et.setText(PeriodSchedule.formatMinutes24h(currentMins[i]));
            box.addView(et);
            inputs[i] = et;
        }
        sv.addView(box);

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Edit Mon–Fri IST Timetable")
                .setView(sv)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        int[] parsed = new int[5];
                        for (int i = 0; i < 5; i++) {
                            int m = PeriodSchedule.parseHHMM(inputs[i].getText().toString());
                            if (m < 60 || m > 23 * 60 + 30) {
                                Toast.makeText(MainActivity.this, "Invalid time in Period " + (i + 1) + " (use HH:MM)", Toast.LENGTH_LONG).show();
                                return;
                            }
                            if (i > 0 && m <= parsed[i - 1]) {
                                Toast.makeText(MainActivity.this, "Period " + (i + 1) + " must be later than Period " + i, Toast.LENGTH_LONG).show();
                                return;
                            }
                            parsed[i] = m;
                        }
                        AppPrefs.savePeriodMinutes(MainActivity.this, parsed);
                        PeriodSchedule.NextSlot next = PeriodSchedule.scheduleNextAlarm(MainActivity.this);
                        DailyFileLogger.logAsync(MainActivity.this, "Schedule", "-", "TIMETABLE_UPDATED", next.label);
                        Toast.makeText(MainActivity.this, "Timetable saved. Next: " + next.label, Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("Reset Default", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        AppPrefs.resetPeriodMinutes(MainActivity.this);
                        PeriodSchedule.scheduleNextAlarm(MainActivity.this);
                        Toast.makeText(MainActivity.this, "Default timetable restored (10:35..15:10)", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showStorageInfoDialog() {
        int[] pMins = AppPrefs.getPeriodMinutes(this);
        PeriodSchedule.NextSlot next = PeriodSchedule.computeNextSlot(this, System.currentTimeMillis());
        String msg = "Mon–Fri IST Slots:\n"
                + "  • Period 1: " + PeriodSchedule.formatMinutes12h(pMins[0]) + "\n"
                + "  • Period 2: " + PeriodSchedule.formatMinutes12h(pMins[1]) + "\n"
                + "  • Period 3: " + PeriodSchedule.formatMinutes12h(pMins[2]) + "\n"
                + "  • Period 4: " + PeriodSchedule.formatMinutes12h(pMins[3]) + "\n"
                + "  • Period 5: " + PeriodSchedule.formatMinutes12h(pMins[4]) + "\n"
                + "  • After P5 / Sat-Sun: otherTeacherJunk (local only)\n\n"
                + "Next Trigger: " + next.label + " (" + PeriodSchedule.formatIst(next.triggerAtMs) + ")\n\n"
                + "Period Native Folders:\n  " + slideRepo.resolvePeriodsRootDir().getAbsolutePath() + "\n\n"
                + "PDF Outbox:\n  " + PdfExporter.resolveOutboxDir(this).getAbsolutePath() + "\n\n"
                + "Daily .txt Logs (open in password-locked File Manager):\n  "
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
                + "(leave blank for Local Outbox mode).");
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
                            ExportLogDb.getInstance(MainActivity.this).resetFailedToPending();
                            UploadQueueManager.tryUploadPendingAsync(MainActivity.this);
                            Toast.makeText(MainActivity.this, "Upload bridge saved", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(MainActivity.this, "Switched to Local Outbox mode", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void triggerManualExport() {
        ExportCoordinator.runExportAsync(this, "Manual", new ExportCoordinator.ExportCallback() {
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
                    UploadQueueManager.tryUploadPendingAsync(MainActivity.this);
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
