package com.classroom.liteboard.ui;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.SeekBar;
import android.widget.TextView;
import com.classroom.liteboard.R;

/**
 * Programmatic S-write-style dark popups with lifecycle-safe display guards.
 */
public final class ToolbarPopupHelper {
    public static final int[] BG_COLORS = {
            0xFF006B5B, 0xFF6B6D9A, 0xFFA8A07A, 0xFF89A894,
            0xFF2B6CF6, 0xFF4A658A, 0xFF78A5B5, 0xFF333E3E
    };

    public static final int[] PEN_COLORS = {
            0xFFFFFFFF, 0xFF000000, 0xFFFF1E1E,
            0xFF00E626, 0xFF1E5BFF, 0xFFE028F0,
            0xFFF2E21C, 0xFFFF6A00, 0xFFF59AB8
    };

    public static final float[] THIN_WIDTHS = {3.0f, 5.5f, 8.5f, 12.5f, 17.0f};
    public static final float[] THICK_WIDTHS = {14.0f, 22.0f, 32.0f, 44.0f, 58.0f};

    public interface OnBackgroundSelected {
        void onSelected(int color, boolean gridEnabled);
    }

    public interface OnPenChanged {
        void onPenChanged(boolean isThick, int color, float width);
    }

    public interface OnEraserChanged {
        void onEraserChanged(boolean strokeMode, float size);
    }

    public interface OnMenuAction {
        void onExportNow();
        void onShowSchedule();
        void onShowLog();
        void onConfigureUpload();
        void onQuit();
    }

    private ToolbarPopupHelper() {}

    public static PopupWindow showBackgroundPopup(final Activity act, View anchor,
                                                  final int currentBg, final boolean currentGrid,
                                                  final OnBackgroundSelected listener) {
        if (act.isFinishing() || act.isDestroyed()) return null;
        final int dp = Math.max(1, (int) act.getResources().getDisplayMetrics().density);
        LinearLayout root = createPanel(act, dp, "Background setting");
        final PopupWindow[] ref = new PopupWindow[1];

        final boolean[] gridState = {currentGrid};
        final int[] bgState = {currentBg};

        LinearLayout gridBox = new LinearLayout(act);
        gridBox.setOrientation(LinearLayout.VERTICAL);
        gridBox.setPadding(12 * dp, 12 * dp, 12 * dp, 8 * dp);

        for (int row = 0; row < 2; row++) {
            LinearLayout rowLayout = new LinearLayout(act);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            rowLayout.setGravity(Gravity.CENTER);
            for (int col = 0; col < 4; col++) {
                final int c = BG_COLORS[row * 4 + col];
                View dot = makeSwatch(act, dp, c, c == currentBg);
                dot.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        bgState[0] = c;
                        listener.onSelected(bgState[0], gridState[0]);
                        safeDismiss(ref[0]);
                    }
                });
                rowLayout.addView(dot);
            }
            gridBox.addView(rowLayout);
        }
        root.addView(gridBox);

        Button gridBtn = makeFlatActionButton(act, dp, currentGrid ? "Grid Lines: ON" : "Grid Lines: OFF");
        gridBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                gridState[0] = !gridState[0];
                listener.onSelected(bgState[0], gridState[0]);
                safeDismiss(ref[0]);
            }
        });
        root.addView(gridBtn);

        ref[0] = showAbove(act, root, anchor, dp);
        return ref[0];
    }

    public static PopupWindow showPenPopup(final Activity act, View anchor,
                                           final boolean startThick,
                                           final int thinColor, final float thinWidth,
                                           final int thickColor, final float thickWidth,
                                           final OnPenChanged listener) {
        if (act.isFinishing() || act.isDestroyed()) return null;
        final int dp = Math.max(1, (int) act.getResources().getDisplayMetrics().density);
        final boolean[] isThick = {startThick};
        final int[] selThinColor = {thinColor};
        final float[] selThinWidth = {thinWidth};
        final int[] selThickColor = {thickColor};
        final float[] selThickWidth = {thickWidth};

        LinearLayout root = createPanel(act, dp, startThick ? "Thick pen setting" : "Thin pen setting");
        final TextView titleView = (TextView) root.getChildAt(0);

        LinearLayout tabs = new LinearLayout(act);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        final Button thinTab = makeTabButton(act, dp, "Thin pen", !startThick);
        final Button thickTab = makeTabButton(act, dp, "Thick pen", startThick);
        tabs.addView(thinTab, new LinearLayout.LayoutParams(0, 42 * dp, 1f));
        tabs.addView(thickTab, new LinearLayout.LayoutParams(0, 42 * dp, 1f));
        root.addView(tabs);

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setPadding(12 * dp, 12 * dp, 14 * dp, 12 * dp);
        body.setGravity(Gravity.CENTER_VERTICAL);

        final LinearLayout swatchesWrap = new LinearLayout(act);
        swatchesWrap.setOrientation(LinearLayout.VERTICAL);

        final LinearLayout sliderWrap = new LinearLayout(act);
        sliderWrap.setOrientation(LinearLayout.VERTICAL);
        sliderWrap.setPadding(16 * dp, 0, 4 * dp, 0);

        final TextView sizeLabel = new TextView(act);
        sizeLabel.setTextColor(0xFFD0D8DC);
        sizeLabel.setTextSize(12f);
        sizeLabel.setText(startThick ? "Thick pen size" : "Thin pen size");
        sliderWrap.addView(sizeLabel);

        final SeekBar seekBar = new SeekBar(act);
        seekBar.setMax(4);
        seekBar.setProgress(nearestIndex(startThick ? THICK_WIDTHS : THIN_WIDTHS,
                startThick ? selThickWidth[0] : selThinWidth[0]));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(160 * dp, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = 8 * dp;
        sliderWrap.addView(seekBar, sbLp);

        LinearLayout ends = new LinearLayout(act);
        ends.setOrientation(LinearLayout.HORIZONTAL);
        TextView tThin = new TextView(act);
        tThin.setText("Thin");
        tThin.setTextColor(0xFFB0BEC5);
        tThin.setTextSize(11f);
        TextView tThick = new TextView(act);
        tThick.setText("Thick");
        tThick.setTextColor(0xFFB0BEC5);
        tThick.setTextSize(11f);
        tThick.setGravity(Gravity.END);
        ends.addView(tThin, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ends.addView(tThick, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sliderWrap.addView(ends);

        final Runnable rebuildSwatches = new Runnable() {
            @Override
            public void run() {
                swatchesWrap.removeAllViews();
                int activeColor = isThick[0] ? selThickColor[0] : selThinColor[0];
                for (int r = 0; r < 3; r++) {
                    LinearLayout row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    for (int c = 0; c < 3; c++) {
                        final int col = PEN_COLORS[r * 3 + c];
                        View dot = makeSwatch(act, dp, col, col == activeColor);
                        final Runnable self = this;
                        dot.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (isThick[0]) {
                                    selThickColor[0] = col;
                                    listener.onPenChanged(true, selThickColor[0], selThickWidth[0]);
                                } else {
                                    selThinColor[0] = col;
                                    listener.onPenChanged(false, selThinColor[0], selThinWidth[0]);
                                }
                                self.run();
                            }
                        });
                        row.addView(dot);
                    }
                    swatchesWrap.addView(row);
                }
            }
        };
        rebuildSwatches.run();

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                int idx = Math.max(0, Math.min(4, progress));
                if (isThick[0]) {
                    selThickWidth[0] = THICK_WIDTHS[idx];
                    listener.onPenChanged(true, selThickColor[0], selThickWidth[0]);
                } else {
                    selThinWidth[0] = THIN_WIDTHS[idx];
                    listener.onPenChanged(false, selThinColor[0], selThinWidth[0]);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });

        thinTab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                isThick[0] = false;
                styleTabButton(thinTab, true);
                styleTabButton(thickTab, false);
                titleView.setText("Thin pen setting");
                sizeLabel.setText("Thin pen size");
                seekBar.setProgress(nearestIndex(THIN_WIDTHS, selThinWidth[0]));
                rebuildSwatches.run();
                listener.onPenChanged(false, selThinColor[0], selThinWidth[0]);
            }
        });

        thickTab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                isThick[0] = true;
                styleTabButton(thinTab, false);
                styleTabButton(thickTab, true);
                titleView.setText("Thick pen setting");
                sizeLabel.setText("Thick pen size");
                seekBar.setProgress(nearestIndex(THICK_WIDTHS, selThickWidth[0]));
                rebuildSwatches.run();
                listener.onPenChanged(true, selThickColor[0], selThickWidth[0]);
            }
        });

        body.addView(swatchesWrap);
        body.addView(sliderWrap);
        root.addView(body);

        return showAbove(act, root, anchor, dp);
    }

    public static PopupWindow showEraserPopup(final Activity act, View anchor,
                                              final boolean isStrokeEraser, final float currentSize,
                                              final OnEraserChanged listener) {
        if (act.isFinishing() || act.isDestroyed()) return null;
        final int dp = Math.max(1, (int) act.getResources().getDisplayMetrics().density);
        LinearLayout root = createPanel(act, dp, "Eraser (Palm auto-erases)");
        final boolean[] strokeMode = {isStrokeEraser};
        final float[] size = {currentSize};

        LinearLayout tabs = new LinearLayout(act);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        final Button bStroke = makeTabButton(act, dp, "Stroke", isStrokeEraser);
        final Button bArea = makeTabButton(act, dp, "Area", !isStrokeEraser);
        tabs.addView(bStroke, new LinearLayout.LayoutParams(120 * dp, 40 * dp));
        tabs.addView(bArea, new LinearLayout.LayoutParams(120 * dp, 40 * dp));
        root.addView(tabs);

        bStroke.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                strokeMode[0] = true;
                styleTabButton(bStroke, true);
                styleTabButton(bArea, false);
                listener.onEraserChanged(true, size[0]);
            }
        });
        bArea.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                strokeMode[0] = false;
                styleTabButton(bStroke, false);
                styleTabButton(bArea, true);
                listener.onEraserChanged(false, size[0]);
            }
        });

        LinearLayout sbBox = new LinearLayout(act);
        sbBox.setOrientation(LinearLayout.VERTICAL);
        sbBox.setPadding(14 * dp, 10 * dp, 14 * dp, 12 * dp);
        SeekBar sb = new SeekBar(act);
        sb.setMax(80);
        sb.setProgress(Math.max(10, Math.min(80, (int) currentSize - 20)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                size[0] = 20f + progress;
                listener.onEraserChanged(strokeMode[0], size[0]);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        sbBox.addView(sb);
        root.addView(sbBox);

        return showAbove(act, root, anchor, dp);
    }

    public static PopupWindow showMenuPopup(final Activity act, View anchor, final OnMenuAction actions) {
        if (act.isFinishing() || act.isDestroyed()) return null;
        final int dp = Math.max(1, (int) act.getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_popup_panel);
        root.setPadding(6 * dp, 8 * dp, 6 * dp, 8 * dp);

        final PopupWindow[] ref = new PopupWindow[1];
        addMenuItem(act, root, dp, "Export PDF now", new Runnable() {
            @Override public void run() { safeDismiss(ref[0]); actions.onExportNow(); }
        });
        addMenuItem(act, root, dp, "Mon-Fri IST schedule", new Runnable() {
            @Override public void run() { safeDismiss(ref[0]); actions.onShowSchedule(); }
        });
        addMenuItem(act, root, dp, "Export & upload log", new Runnable() {
            @Override public void run() { safeDismiss(ref[0]); actions.onShowLog(); }
        });
        addMenuItem(act, root, dp, "Google Drive bridge setup", new Runnable() {
            @Override public void run() { safeDismiss(ref[0]); actions.onConfigureUpload(); }
        });
        addMenuItem(act, root, dp, "Quit safely", new Runnable() {
            @Override public void run() { safeDismiss(ref[0]); actions.onQuit(); }
        });

        ref[0] = showAbove(act, root, anchor, dp);
        return ref[0];
    }

    private static void safeDismiss(PopupWindow pw) {
        try {
            if (pw != null && pw.isShowing()) {
                pw.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void addMenuItem(Activity act, LinearLayout parent, int dp, String label, final Runnable onClick) {
        TextView tv = new TextView(act);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(15f);
        tv.setPadding(16 * dp, 12 * dp, 24 * dp, 12 * dp);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onClick.run(); }
        });
        parent.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private static LinearLayout createPanel(Activity act, int dp, String title) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_popup_panel);

        TextView tv = new TextView(act);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(16 * dp, 10 * dp, 16 * dp, 10 * dp);
        tv.setBackgroundColor(0xFF23272A);
        root.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private static View makeSwatch(Activity act, int dp, int color, boolean selected) {
        View v = new View(act);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(color);
        if (selected) {
            gd.setStroke(3 * dp, 0xFF3B8AF7);
        } else {
            gd.setStroke(1 * dp, 0x55FFFFFF);
        }
        v.setBackground(gd);
        int sz = 30 * dp;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
        int m = 6 * dp;
        lp.setMargins(m, m, m, m);
        v.setLayoutParams(lp);
        return v;
    }

    private static Button makeTabButton(Activity act, int dp, String text, boolean active) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setPadding(8 * dp, 4 * dp, 8 * dp, 4 * dp);
        styleTabButton(b, active);
        return b;
    }

    private static void styleTabButton(Button b, boolean active) {
        b.setBackgroundColor(active ? 0xFF3B8AF7 : 0xFF32373C);
        b.setTextColor(Color.WHITE);
    }

    private static Button makeFlatActionButton(Activity act, int dp, String text) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13f);
        b.setBackgroundColor(0xFF383E44);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40 * dp);
        lp.setMargins(12 * dp, 4 * dp, 12 * dp, 12 * dp);
        b.setLayoutParams(lp);
        return b;
    }

    private static PopupWindow showAbove(Activity act, View content, View anchor, int dp) {
        if (act.isFinishing() || act.isDestroyed() || anchor == null || anchor.getWindowToken() == null) {
            return null;
        }
        try {
            content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int pw = content.getMeasuredWidth();
            int ph = content.getMeasuredHeight();
            PopupWindow popup = new PopupWindow(content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            popup.setOutsideTouchable(true);

            int[] loc = new int[2];
            anchor.getLocationOnScreen(loc);
            int x = Math.max(12 * dp, loc[0] + (anchor.getWidth() - pw) / 2);
            int y = Math.max(12 * dp, loc[1] - ph - 12 * dp);
            popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
            return popup;
        } catch (Throwable e) {
            return null;
        }
    }

    private static int nearestIndex(float[] arr, float val) {
        int best = 0;
        float bestDiff = Math.abs(arr[0] - val);
        for (int i = 1; i < arr.length; i++) {
            float d = Math.abs(arr[i] - val);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }
}
