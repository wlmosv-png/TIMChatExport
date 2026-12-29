package io.github.wlmosv_png.timchat;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 导出/同步时在 TIM 界面上的进度卡（TIM 进程内）。
 *
 * 交互：
 *   · 按住卡片拖动 → 换位置（松手停住，位置会记住）
 *   · 右下角「⇕」上下拖 → 改高度（显示多少行日志）
 *   · 右上角「×」收起
 * 外观：跟随系统深/浅色（读 Activity 的 uiMode）。
 */
final class ExportUi {
    private static final String TAG_VIEW = "timchat_export_card";
    private static WeakReference<Activity> actRef = null;
    private static final Handler H = new Handler(Looper.getMainLooper());

    private static final int MAX_LINES = 40;
    private static final int MIN_LINES = 2;
    private static final SimpleDateFormat TS = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static TextView logView;
    private static android.widget.ScrollView logScroll;
    private static TextView pctView;
    private static View barFill;
    private static LinearLayout barTrack;
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static int curPct = -1;
    private static int visibleLines = 7;
    private static LinearLayout miniCapsule;
    private static TextView miniPct;
    private static TextView detailTv;
    private static TextView elapsedTv;
    private static long startedAt;
    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            if (elapsedTv == null) return;
            long sec = Math.max(0, (System.currentTimeMillis() - startedAt) / 1000L);
            elapsedTv.setText(sec + "s");
            H.postDelayed(this, 1000);
        }
    };
    private static float lastX = -1, lastY = -1;
    private static boolean hasPos = false;

    private ExportUi() {}

    static void attach(Activity a) {
        if (a != null) actRef = new WeakReference<>(a);
    }

    private static boolean dark(Activity a) {
        try {
            return (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return true;
        }
    }

    static void show(Context app, String title, String sub) {
        showRetry(title, sub, 0);
    }

    private static void showRetry(String title, String sub, final int attempt) {
        H.post(() -> {
            Activity a = actRef == null ? null : actRef.get();
            if ((a == null || a.isFinishing()) && attempt < 12) {
                // 广播可能比 TIM 的 Activity onResume 先到（刚被拉回前台时），稍后重试
                H.postDelayed(() -> showRetry(title, sub, attempt + 1), 250);
                return;
            }
            if (a == null || a.isFinishing()) {
                android.util.Log.w("TimChat", "ExportUi.show: no activity after retries");
                return;
            }
            try {
                ViewGroup decor = (ViewGroup) a.getWindow().getDecorView();
                remove(decor);
                lines.clear();
                curPct = -1;
                startedAt = System.currentTimeMillis();
                H.removeCallbacks(TICK);
                H.post(TICK);
                final float d = a.getResources().getDisplayMetrics().density;
                final boolean dark = dark(a);

                final int cBgTop = dark ? 0xFF0D1117 : 0xFFFFFFFF;
                final int cBgBot = dark ? 0xFF0A0E14 : 0xFFF4F6FB;
                final int cInk = dark ? 0xFFD7E3F4 : 0xFF16202E;
                final int cInk2 = dark ? 0xFF5C6B80 : 0xFF6B7790;
                final int cAcc = dark ? 0xFF33FF88 : 0xFF1F8A4C;
                final int cLine = dark ? 0x3333FF88 : 0x221F6FEB;
                final int cTrack = dark ? 0xFF16202E : 0xFFE6ECF6;
                final int cLog = dark ? 0xFF8FE3B0 : 0xFF2B3B52;

                final LinearLayout card = new LinearLayout(a);
                card.setTag(TAG_VIEW);
                card.setOrientation(LinearLayout.VERTICAL);
                GradientDrawable bg = new GradientDrawable();
                bg.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
                bg.setColors(new int[]{cBgTop, cBgBot});
                bg.setCornerRadius(16 * d);
                bg.setStroke((int) (1 * d), cLine);
                card.setBackground(bg);
                card.setPadding((int) (16 * d), (int) (12 * d), (int) (16 * d), (int) (12 * d));
                card.setElevation(12 * d);

                // ---- 标题行 ----
                LinearLayout head = new LinearLayout(a);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);

                TextView prompt = new TextView(a);
                prompt.setText("$ ");
                prompt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                prompt.setTypeface(Typeface.create("monospace", Typeface.BOLD));
                prompt.setTextColor(cAcc);
                head.addView(prompt);

                TextView t = new TextView(a);
                t.setText(title);
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                t.setTypeface(Typeface.create("monospace", Typeface.BOLD));
                t.setTextColor(cInk);
                head.addView(t, new LinearLayout.LayoutParams(0, -2, 1));

                pctView = new TextView(a);
                pctView.setText("0%");
                pctView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                pctView.setTypeface(Typeface.create("monospace", Typeface.BOLD));
                pctView.setTextColor(cAcc);
                head.addView(pctView);

                TextView fold = new TextView(a);
                fold.setText("—");
                fold.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                fold.setTextColor(cInk2);
                fold.setPadding((int) (10 * d), (int) (0), (int) (4 * d), (int) (0));
                fold.setOnClickListener(v -> collapse(a, d, dark, cAcc, cInk, cLine));
                head.addView(fold);

                TextView close = new TextView(a);
                close.setText("×");
                close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                close.setTextColor(cInk2);
                close.setPadding((int) (12 * d), (int) (0), (int) (2 * d), (int) (0));
                close.setOnClickListener(v -> hide());
                head.addView(close);
                card.addView(head);

                // ---- 进度条 ----
                barTrack = new LinearLayout(a);
                barTrack.setOrientation(LinearLayout.HORIZONTAL);
                GradientDrawable trackBg = new GradientDrawable();
                trackBg.setColor(cTrack);
                trackBg.setCornerRadius(2 * d);
                barTrack.setBackground(trackBg);
                LinearLayout.LayoutParams btp = new LinearLayout.LayoutParams(-1, (int) (4 * d));
                btp.topMargin = (int) (9 * d);
                card.addView(barTrack, btp);

                barFill = new View(a);
                GradientDrawable fillBg = new GradientDrawable();
                fillBg.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);
                fillBg.setColors(dark ? new int[]{0xFF33FF88, 0xFF4C9AFF}
                        : new int[]{0xFF1F8A4C, 0xFF3A66D8});
                fillBg.setCornerRadius(2 * d);
                barFill.setBackground(fillBg);
                barTrack.addView(barFill, new LinearLayout.LayoutParams(0, -1));

                // ---- 日志区 ----
                logScroll = new android.widget.ScrollView(a);
                logScroll.setVerticalScrollBarEnabled(false);
                logScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
                logView = new TextView(a);
                logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                logView.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
                logView.setTextColor(cLog);
                logView.setLineSpacing((int) (2 * d), 1.12f);
                logView.setSingleLine(false);
                logScroll.addView(logView, new android.widget.FrameLayout.LayoutParams(-1, -2));
                LinearLayout.LayoutParams lvp = new LinearLayout.LayoutParams(-1, (int) (visibleLines * 15 * d));
                lvp.topMargin = (int) (9 * d);
                card.addView(logScroll, lvp);

                // ---- 副标题 ----
                // ---- 细节行：当前阶段 + 已用时（每秒跳一次，免得看着像卡死） ----
                final LinearLayout detailRow = new LinearLayout(a);
                detailRow.setOrientation(LinearLayout.HORIZONTAL);
                detailRow.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams drp = new LinearLayout.LayoutParams(-1, -2);
                drp.topMargin = (int) (6 * d);
                detailTv = new TextView(a);
                detailTv.setText("准备中…");
                detailTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                detailTv.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
                detailTv.setTextColor(cInk2);
                detailTv.setSingleLine(true);
                detailTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                detailRow.addView(detailTv, new LinearLayout.LayoutParams(0, -2, 1));
                elapsedTv = new TextView(a);
                elapsedTv.setText("0s");
                elapsedTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                elapsedTv.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
                elapsedTv.setTextColor(cInk2);
                elapsedTv.setPadding((int) (8 * d), 0, 0, 0);
                detailRow.addView(elapsedTv);
                card.addView(detailRow, drp);

                TextView s = new TextView(a);
                s.setText(sub);
                s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                s.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
                s.setTextColor(cInk2);
                s.setLineSpacing((int) (2 * d), 1.2f);
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
                sp.topMargin = (int) (7 * d);
                card.addView(s, sp);

                // ---- 右下角拖动柄 —— 上下拖改日志行数 ----
                TextView grip = new TextView(a);
                grip.setText("⇕");
                grip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                grip.setTextColor(cInk2);
                grip.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                grip.setPadding((int) (10 * d), (int) (4 * d), (int) (2 * d), (int) (2 * d));
                LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-1, -2);
                card.addView(grip, gp);
                grip.setOnTouchListener(new View.OnTouchListener() {
                    float startY; int startLines;
                    @Override public boolean onTouch(View v, MotionEvent ev) {
                        switch (ev.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                startY = ev.getRawY();
                                startLines = visibleLines;
                                return true;
                            case MotionEvent.ACTION_MOVE: {
                                float dy = ev.getRawY() - startY;
                                int add = (int) (dy / (13 * d));
                                int nl = Math.max(MIN_LINES, Math.min(MAX_LINES, startLines + add));
                                if (nl != visibleLines) {
                                    visibleLines = nl;
                                    if (logScroll != null) {
                                        final android.widget.ScrollView sc = logScroll;
                                        ViewGroup.LayoutParams lp0 = sc.getLayoutParams();
                                        lp0.height = (int) (visibleLines * 15 * d);
                                        sc.setLayoutParams(lp0);
                                        sc.post(() -> { android.widget.ScrollView s2 = sc; s2.fullScroll(View.FOCUS_DOWN); });
                                    }
                                }
                                return true;
                            }
                            default: return false;
                        }
                    }
                });

                // ---- 拖动手柄：标题文字（$ prompt + title）可拖；按钮保持可点 ----
                final View.OnTouchListener dragL = new View.OnTouchListener() {
                    float downX, downY, startTx, startTy;
                    boolean moved;
                    @Override public boolean onTouch(View v, MotionEvent ev) {
                        // v 是标题文字，拖动的是整张 card（在 decor 的父级里移动）
                        View cv = card;
                        ViewGroup parent = (ViewGroup) cv.getParent();
                        if (parent == null) return false;
                        switch (ev.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                downX = ev.getRawX(); downY = ev.getRawY();
                                startTx = cv.getX(); startTy = cv.getY();
                                moved = false;
                                return true;
                            case MotionEvent.ACTION_MOVE: {
                                float dx = ev.getRawX() - downX, dy = ev.getRawY() - downY;
                                if (!moved && (Math.abs(dx) > 6 * d || Math.abs(dy) > 6 * d)) moved = true;
                                if (moved) {
                                    float nx = startTx + dx, ny = startTy + dy;
                                    float maxX = Math.max(0, parent.getWidth() - cv.getWidth());
                                    float maxY = Math.max(0, parent.getHeight() - cv.getHeight());
                                    nx = Math.max(0, Math.min(maxX, nx));
                                    ny = Math.max(0, Math.min(maxY, ny));
                                    cv.setX(nx); cv.setY(ny);
                                    lastX = nx; lastY = ny; hasPos = true;
                                }
                                return true;
                            }
                            case MotionEvent.ACTION_UP:
                            case MotionEvent.ACTION_CANCEL:
                                return true;
                        }
                        return false;
                    }
                };
                prompt.setOnTouchListener(dragL);
                t.setOnTouchListener(dragL);

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.leftMargin = (int) (18 * d);
                lp.rightMargin = (int) (18 * d);
                lp.topMargin = (int) (120 * d);
                decor.addView(card, lp);

                if (hasPos) {
                    card.post(() -> {
                        ViewGroup p = (ViewGroup) card.getParent();
                        if (p == null || p.getWidth() == 0) return;
                        float maxX = Math.max(0, p.getWidth() - card.getWidth());
                        float maxY = Math.max(0, p.getHeight() - card.getHeight());
                        card.setX(Math.max(0, Math.min(maxX, lastX)));
                        card.setY(Math.max(0, Math.min(maxY, lastY)));
                    });
                }

                appendLine("$ timchat --export");
                appendLine("等待 TIM 数据解密…");
            } catch (Throwable t) {
                android.util.Log.e("TimChat", "ExportUi.show failed", t);
            }
        });
    }

    /** 折叠成小胶囊（只在 decor 上放一个小药丸，显示百分比），点它展开回卡片。 */
    private static void collapse(final Activity a, final float d, final boolean dark,
                                 final int cAcc, final int cInk, final int cLine) {
        try {
            final ViewGroup decor = (ViewGroup) a.getWindow().getDecorView();
            View card = decor.findViewWithTag(TAG_VIEW);
            if (card == null) return;
            final float cx = card.getX(), cy = card.getY();
            card.setVisibility(View.GONE);

            final LinearLayout pill = new LinearLayout(a);
            pill.setOrientation(LinearLayout.HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
            bg.setColors(dark ? new int[]{0xFF0D1117, 0xFF0A0E14} : new int[]{0xFFFFFFFF, 0xFFF4F6FB});
            bg.setCornerRadius(20 * d);
            bg.setStroke((int) (1 * d), cLine);
            pill.setBackground(bg);
            pill.setPadding((int) (12 * d), (int) (6 * d), (int) (12 * d), (int) (6 * d));
            pill.setElevation(12 * d);

            TextView dot = new TextView(a);
            dot.setText("●");
            dot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
            dot.setTextColor(cAcc);
            pill.addView(dot);

            miniPct = new TextView(a);
            miniPct.setText(curPct < 0 ? "…" : Math.max(0, curPct) + "%");
            miniPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            miniPct.setTypeface(Typeface.create("monospace", Typeface.BOLD));
            miniPct.setTextColor(cInk);
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-2, -2);
            mp.leftMargin = (int) (6 * d);
            pill.addView(miniPct, mp);

            pill.setOnClickListener(v -> {
                try {
                    decor.removeView(pill);
                } catch (Throwable ignored) {}
                miniCapsule = null;
                miniPct = null;
                View c2 = decor.findViewWithTag(TAG_VIEW);
                if (c2 != null) c2.setVisibility(View.VISIBLE);
            });
            pill.setOnTouchListener(new View.OnTouchListener() {
                float dx0, dy0, x0, y0; boolean moved;
                @Override public boolean onTouch(View v, MotionEvent ev) {
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            dx0 = ev.getRawX(); dy0 = ev.getRawY();
                            x0 = v.getX(); y0 = v.getY(); moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            float dx = ev.getRawX() - dx0, dy = ev.getRawY() - dy0;
                            if (!moved && (Math.abs(dx) > 5 * d || Math.abs(dy) > 5 * d)) moved = true;
                            if (moved) {
                                v.setX(Math.max(0, Math.min(decor.getWidth() - v.getWidth(), x0 + dx)));
                                v.setY(Math.max(0, Math.min(decor.getHeight() - v.getHeight(), y0 + dy)));
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                            if (moved) return true;
                            v.performClick();
                            return true;
                    }
                    return false;
                }
            });

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = (int) Math.max(0, cx);
            lp.topMargin = (int) Math.max(0, cy);
            decor.addView(pill, lp);
            miniCapsule = pill;
        } catch (Throwable ignored) {}
    }

    /** 更新「细节行」：当前阶段 / 子任务进度，例如「会话 3/16 · 媒体 12」。 */
    static void detail(String msg) {
        if (msg == null) return;
        H.post(() -> {
            if (detailTv != null) detailTv.setText(msg);
            // 胶囊里只放百分比（progress() 负责），别把 detail 塞进去撑破胶囊

        });
    }

    static void progress(int pct) {
        final int p = Math.max(0, Math.min(100, pct));
        curPct = p;
        H.post(() -> {
            if (miniPct != null) miniPct.setText(p + "%");
            if (pctView == null) return;
            pctView.setText(p + "%");
            if (barTrack != null && barFill != null) {
                int w = barTrack.getWidth();
                if (w > 0) {
                    ViewGroup.LayoutParams lp = barFill.getLayoutParams();
                    lp.width = (int) (w * (p / 100f));
                    barFill.setLayoutParams(lp);
                } else {
                    barTrack.post(() -> {
                        if (barTrack != null && barFill != null) {
                            int ww = barTrack.getWidth();
                            if (ww > 0) {
                                ViewGroup.LayoutParams p2 = barFill.getLayoutParams();
                                p2.width = (int) (ww * (curPct / 100f));
                                barFill.setLayoutParams(p2);
                            }
                        }
                    });
                }
            }
        });
    }

    static void log(String msg) {
        if (msg == null) return;
        final String line = TS.format(new Date()) + "  " + msg;
        H.post(() -> appendLine(line));
    }

    private static void appendLine(String line) {
        lines.addLast(line);
        while (lines.size() > MAX_LINES) lines.removeFirst();
        if (logView == null) return;
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (String l : lines) {
            if (i++ > 0) sb.append('\n');
            sb.append(l);
        }
        logView.setText(sb.toString());
        if (logScroll != null) {
            final android.widget.ScrollView sc = logScroll;
            sc.post(() -> sc.fullScroll(View.FOCUS_DOWN));
        }
    }

    static void hide() {
        H.post(() -> {
            Activity a = actRef == null ? null : actRef.get();
            if (a == null) return;
            try {
                View d = a.getWindow().getDecorView();
                if (d instanceof ViewGroup) {
                    remove((ViewGroup) d);
                    if (miniCapsule != null) {
                        try { ((ViewGroup) d).removeView(miniCapsule); } catch (Throwable ignored) {}
                        miniCapsule = null;
                        miniPct = null;
                    }
                }
            } catch (Throwable ignored) {}
        });
    }

    private static void remove(ViewGroup decor) {
        View old = decor.findViewWithTag(TAG_VIEW);
        if (old instanceof ViewGroup) decor.removeView(old);
        logView = null;
        logScroll = null;
        pctView = null;
        barFill = null;
        barTrack = null;
        miniCapsule = null;
        miniPct = null;
        detailTv = null;
        elapsedTv = null;
        H.removeCallbacks(TICK);
    }
}
