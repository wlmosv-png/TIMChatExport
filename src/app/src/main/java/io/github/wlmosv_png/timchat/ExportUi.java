package io.github.wlmosv_png.timchat;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * 导出时在 TIM 界面上的进度卡片（TIM 进程内）。
 * 背景：TIM 被切到后台后会被 ColorOS 冻结 → 导出线程停住；
 * 所以 App 发起导出后会先把 TIM 拉回前台，并在这里显示「正在导出…」。
 */
final class ExportUi {
    private static final String TAG_VIEW = "timchat_export_card";
    private static WeakReference<Activity> actRef = null;
    private static final Handler H = new Handler(Looper.getMainLooper());

    private ExportUi() {}

    static void attach(Activity a) {
        if (a != null) actRef = new WeakReference<>(a);
    }

    static void show(Context app, String title, String sub) {
        H.post(() -> {
            Activity a = actRef == null ? null : actRef.get();
            if (a == null || a.isFinishing()) return;
            try {
                ViewGroup decor = (ViewGroup) a.getWindow().getDecorView();
                remove(decor);
                float d = a.getResources().getDisplayMetrics().density;

                LinearLayout card = new LinearLayout(a);
                card.setTag(TAG_VIEW);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setGravity(Gravity.CENTER);
                GradientDrawable bg = new GradientDrawable();
                bg.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
                bg.setColors(new int[]{0xFF1A2233, 0xFF161C28});
                bg.setCornerRadius(20 * d);
                bg.setStroke((int) (1 * d), 0x334C9AFF);
                card.setBackground(bg);
                card.setPadding((int) (22 * d), (int) (18 * d), (int) (22 * d), (int) (18 * d));
                card.setElevation(14 * d);

                // 旋转加载环：圆底静止，只转 ⟳ 符号（整块圆跟着翻会显得诡异）
                int sz = (int) (34 * d);
                FrameLayout spinRing = new FrameLayout(a);
                GradientDrawable ringBg = new GradientDrawable();
                ringBg.setShape(GradientDrawable.OVAL);
                ringBg.setColors(new int[]{0xFF1E2A40, 0xFF161C28});
                ringBg.setStroke((int) (1.5 * d), 0x4D4C9AFF);
                spinRing.setBackground(ringBg);
                TextView spinner = new TextView(a);
                spinner.setText("⟳");
                spinner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
                spinner.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                spinner.setTextColor(0xFF4C9AFF);
                spinner.setGravity(Gravity.CENTER);
                spinner.setIncludeFontPadding(false);
                android.animation.ObjectAnimator spin = android.animation.ObjectAnimator.ofFloat(
                        spinner, "rotation", 0f, 360f);
                spin.setDuration(900);
                spin.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                spin.setInterpolator(new android.view.animation.LinearInterpolator());
                spinner.setTag(spin);
                spin.start();
                spinRing.addView(spinner, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                card.addView(spinRing, new LinearLayout.LayoutParams(sz, sz));

                TextView t = new TextView(a);
                t.setText(title);
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                t.setTextColor(0xFFE9EDF5);
                t.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-2, -2);
                tp.topMargin = (int) (12 * d);
                card.addView(t, tp);

                TextView s = new TextView(a);
                s.setText(sub);
                s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                s.setTextColor(0xFF8B97AA);
                s.setGravity(Gravity.CENTER);
                s.setLineSpacing((int) (3 * d), 1.3f);
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
                sp.topMargin = (int) (6 * d);
                card.addView(s, sp);

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.topMargin = (int) (120 * d);
                decor.addView(card, lp);
            } catch (Throwable ignored) {}
        });
    }

    static void hide() {
        H.post(() -> {
            Activity a = actRef == null ? null : actRef.get();
            if (a == null) return;
            try {
                View d = a.getWindow().getDecorView();
                if (d instanceof ViewGroup) remove((ViewGroup) d);
            } catch (Throwable ignored) {}
        });
    }

    private static void remove(ViewGroup decor) {
        View old = decor.findViewWithTag(TAG_VIEW);
        if (!(old instanceof ViewGroup)) return;
        ViewGroup card = (ViewGroup) old;
        // 停掉进度卡里的旋转动画，避免残留
        for (int i = 0; i < card.getChildCount(); i++) {
            Object tag = card.getChildAt(i).getTag();
            if (tag instanceof android.animation.ObjectAnimator) {
                ((android.animation.ObjectAnimator) tag).cancel();
            }
        }
        decor.removeView(card);
    }
}
