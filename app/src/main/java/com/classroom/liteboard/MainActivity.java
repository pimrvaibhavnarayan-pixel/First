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
import com.classroom.liteboard.util.CrashGuard;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * SensesLiteBoard Milestone 1.1 — Crash-hardened & RAM-optimized for Senses 75IP1000
 * (Android 8.0 API 26, ~512 MB free RAM).
 *
 * Milestone 1.1 upgrades:
 * - RGB_565 backing bitmap (~4.1 MB vs 8.3 MB) with OOM tier step-down & onTrimMemory hooks.
 * - Thread-safe live-stroke locking + I/O flush barrier so background exports never race or crash.
 * - Strict Mon-Fri period chunking (Period1..Period5) + automatic {date}_otherTeacherJunk.pdf
 *   isolation for anything written after 3:10 PM IST or on weekends.
 * - CrashGuard emergency slide flush + diagnostic log.
 */
public final class MainActivity extends Activity implements ExportCoordinator.ActiveSlideProvider {
    private static final int REQ_STORAGE = 1001;

    private WhiteboardView boardView;
    private SlideRepository slideRepo;
    private List<SlideRepository.SlideMeta> slideMetaList;
    private int currentSlideIndex = 0;

    private LinearLayout centerToolbar;
    private LinearLayout rightToolbar;
    private ImageButton btnMenu, btnToggleBar, btnLogQuick;
    private ImageButton btnBg, btnThinPen, btnThickPen, btnEraser, btnUndo, btnRedo, btnClear;
    private ImageButton btnAddSlide, btnPrevSlide, btnNextSlide;
    private TextView txtPageCounter;
    private boolean toolbarExpanded = true;
    private PopupWindow activePopup;
    private AlertDialog activeDialog;

    private ConnectivityManager.NetworkCallback networkCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        slideRepo = SlideRepository.getInstance(this);
        buildUi();
        enterImmersiveMode();
        requestStoragePermissionIfNeeded();
        loadOrCreateSession();

        ExportCoordinator.setActiveSlideProvider(this);
        PeriodSchedule.scheduleNextAlarm(this);
        PeriodSchedule.catchUpMissedSlotIfNeeded(this);
        registerNetworkRetryCallback();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersiveMode();
        ExportCoordinator.setActiveSlideProvider(this);
        PeriodSchedule.scheduleNextAlarm(this);
        ExportCoordinator.sweepJunkAsync(this);
        if (UploadQueueManager.isOnline(this) && UploadConfig.isBridgeConfigured(this)) {
            UploadQueueManager.tryUploadPendingAsync(this);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        dismissActivePopup();
        flushCurrentSlideAsync();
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
        ExportCoordinator.setActiveSlideProvider(null);
        unregisterNetworkRetryCallback();
        dismissActivePopup();
        dismissActiveDialog();
        SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
        if (snap != null) {
            slideRepo.saveSlideBlocking(snap);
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

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE && grantResults != null && grantResults.length > 0) {
            if (grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                PeriodSchedule.catchUpMissedSlotIfNeeded(this);
                if (UploadQueueManager.isOnline(this) && UploadConfig.isBridgeConfigured(this)) {
                    UploadQueueManager.tryUploadPendingAsync(this);
                }
            }
        }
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
        });
        root.addView(boardView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout leftCluster = new LinearLayout(this);
        leftCluster.setOrientation(LinearLayout.HORIZONTAL);
        leftCluster.setGravity(Gravity.CENTER_VERTICAL);
        btnMenu = makeRoundBtn(dp, 40, R.drawable.ic_menu, "Menu");
        btnToggleBar = makeRoundBtn(dp, 40, R.drawable.ic_chevron_down, "Hide toolbar");
        btnLogQuick = makeRoundBtn(dp, 40, R.drawable.ic_log, "Export log");
        leftCluster.addView(btnMenu);
        leftCluster.addView(btnToggleBar);
        leftCluster.addView(btnLogQuick);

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
        btnUndo = makeRoundBtn(dp, 46, R.drawable.ic_undo, "Undo");
        btnRedo = makeRoundBtn(dp, 46, R.drawable.ic_redo, "Redo");
        btnClear = makeRoundBtn(dp, 46, R.drawable.ic_clear, "Clear page");

        centerToolbar.addView(btnBg);
        centerToolbar.addView(btnThinPen);
        centerToolbar.addView(btnThickPen);
        centerToolbar.addView(btnEraser);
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
                            @Override public void onExportNow() { triggerManualExport(); }
                            @Override public void onShowSchedule() { showScheduleDialog(); }
                            @Override public void onShowLog() { showExportLogDialog(); }
                            @Override public void onConfigureUpload() { showUploadBridgeDialog(); }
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
                btnLogQuick.setVisibility(vis);
                btnToggleBar.setImageResource(toolbarExpanded ? R.drawable.ic_chevron_down : R.drawable.ic_chevron_up);
            }
        });

        btnLogQuick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showExportLogDialog();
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
                    boardView.setActiveTool(WhiteboardView.TOOL_STROKE_ERASER);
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
                                    refreshToolHighlights();
                                }
                            });
                }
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
                showSafeDialog(new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Clear this slide?")
                        .setMessage("All strokes on this slide will be cleared (you can still press Undo).")
                        .setPositiveButton("Clear", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { boardView.clearPage(); }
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
                        } else {
                            boardView.setThinPen(color, width);
                            boardView.setActiveTool(WhiteboardView.TOOL_THIN_PEN);
                        }
                        refreshToolHighlights();
                    }
                });
    }

    private void loadOrCreateSession() {
        slideMetaList = slideRepo.listAllMeta();
        if (slideMetaList.isEmpty()) {
            SlideData first = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, true);
            slideMetaList = slideRepo.listAllMeta();
            currentSlideIndex = 0;
            boardView.setSlide(first);
        } else {
            currentSlideIndex = slideMetaList.size() - 1;
            SlideData last = slideRepo.loadSlide(slideMetaList.get(currentSlideIndex).slideId);
            if (last == null) {
                last = slideRepo.createNewSlide(SlideData.DEFAULT_BG_COLOR, true);
                slideMetaList = slideRepo.listAllMeta();
                currentSlideIndex = slideMetaList.size() - 1;
            }
            boardView.setSlide(last);
        }
        updatePageCounter();
    }

    private void advanceToFreshSlide() {
        SlideData prevSnap = boardView.snapshotCurrentSlide();
        int bg = prevSnap != null ? prevSnap.backgroundColor : SlideData.DEFAULT_BG_COLOR;
        boolean grid = prevSnap == null || prevSnap.gridEnabled;

        if (prevSnap != null) {
            slideRepo.saveSlideAsync(prevSnap);
        }

        SlideData next = slideRepo.createNewSlide(bg, grid);
        slideMetaList = slideRepo.listAllMeta();
        currentSlideIndex = slideMetaList.size() - 1;
        boardView.setSlide(next);
        updatePageCounter();
    }

    private void switchToSlide(int targetIndex) {
        if (slideMetaList == null || targetIndex < 0 || targetIndex >= slideMetaList.size()) return;
        flushCurrentSlideAsync();
        currentSlideIndex = targetIndex;
        SlideData target = slideRepo.loadSlide(slideMetaList.get(targetIndex).slideId);
        if (target != null) {
            boardView.setSlide(target);
        }
        updatePageCounter();
    }

    private void flushCurrentSlideAsync() {
        SlideData snap = boardView != null ? boardView.snapshotCurrentSlide() : null;
        if (snap != null) {
            slideRepo.saveSlideAsync(snap);
        }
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

    private void showScheduleDialog() {
        PeriodSchedule.NextSlot next = PeriodSchedule.computeNextSlot(System.currentTimeMillis());
        String outboxPath = PdfExporter.resolveOutboxDir(this).getAbsolutePath();
        String mode = UploadConfig.isBridgeConfigured(this)
                ? "Auto-upload via private Apps Script bridge (retries when hotspot returns)"
                : "Local Outbox mode (ready for FolderSync / Autosync or Apps Script bridge)";

        String msg = "Timezone: IST (Asia/Kolkata)\n"
                + "Active Days: Monday - Friday\n\n"
                + "Period PDF Chunks (1 PDF per period):\n"
                + "  - 10:35 AM -> {date}_Period1.pdf\n"
                + "  - 11:15 AM -> {date}_Period2.pdf\n"
                + "  -  1:00 PM -> {date}_Period3.pdf\n"
                + "  -  2:30 PM -> {date}_Period4.pdf\n"
                + "  -  3:10 PM -> {date}_Period5.pdf\n"
                + "  - After 3:10 PM / Sat-Sun -> {date}_otherTeacherJunk.pdf (local only)\n\n"
                + "Next Trigger: " + next.label + " (" + PeriodSchedule.formatIst(next.triggerAtMs) + ")\n"
                + "Blank Pages: Automatically removed\n"
                + "Outbox Folder: " + outboxPath + "\n"
                + "Upload Mode: " + mode;

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Automated Schedule & Outbox")
                .setMessage(msg)
                .setPositiveButton("OK", null));
    }

    private void showExportLogDialog() {
        ExportLogDb db = ExportLogDb.getInstance(this);
        List<ExportLogDb.LogEntry> logs = db.getRecentLogs(30);
        SimpleDateFormat sdf = new SimpleDateFormat("dd MMM HH:mm", Locale.US);
        sdf.setTimeZone(PeriodSchedule.IST);

        StringBuilder sb = new StringBuilder();
        sb.append("Outbox: ").append(PdfExporter.resolveOutboxDir(this).getAbsolutePath()).append("\n");
        sb.append("Network: ").append(UploadQueueManager.isOnline(this) ? "Online" : "Offline (uploads queued)").append("\n");
        sb.append("Pending uploads: ").append(db.countPending()).append("\n\n");

        if (logs.isEmpty()) {
            sb.append("No PDFs exported yet. Write on slides and tap '+' - PDFs generate automatically at each Mon-Fri IST slot or via 'Export PDF now'.");
        } else {
            for (int i = 0; i < logs.size(); i++) {
                ExportLogDb.LogEntry e = logs.get(i);
                sb.append(sdf.format(new Date(e.createdAt)))
                        .append(" | ").append(e.filename)
                        .append(" (").append(e.pageCount).append("p)")
                        .append("\n   Status: ").append(e.uploadStatus);
                if (e.retryCount > 0) {
                    sb.append(" [retries=").append(e.retryCount).append("]");
                }
                if (e.lastError != null && !e.lastError.isEmpty()) {
                    sb.append(" - ").append(e.lastError);
                }
                sb.append("\n\n");
            }
        }

        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        int p = (int) (16 * Math.max(1f, getResources().getDisplayMetrics().density));
        tv.setPadding(p, p, p, p);
        tv.setText(sb.toString());
        tv.setTextSize(13f);
        sv.addView(tv);

        showSafeDialog(new AlertDialog.Builder(this)
                .setTitle("Export & Upload Log")
                .setView(sv)
                .setPositiveButton("Close", null)
                .setNeutralButton("Retry Pending", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        ExportLogDb.getInstance(MainActivity.this).resetFailedToPending();
                        UploadQueueManager.tryUploadPendingAsync(MainActivity.this);
                        Toast.makeText(MainActivity.this, "Upload queue triggered", Toast.LENGTH_SHORT).show();
                    }
                }));
    }

    private void showUploadBridgeDialog() {
        int dp = Math.max(1, (int) getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(18 * dp, 12 * dp, 18 * dp, 4 * dp);

        TextView hint = new TextView(this);
        hint.setText("Optional: paste your private Google Apps Script Web App URL & secret token "
                + "(no Google password needed). Leave blank to save locally to /sdcard/SensesNotes/Outbox/.");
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
            final Context appCtx = getApplicationContext();
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    UploadQueueManager.tryUploadPendingAsync(appCtx);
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
