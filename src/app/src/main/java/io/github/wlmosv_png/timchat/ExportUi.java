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

                // 三点脉动波浪：三个圆点依次缩放，表示进行中（克制、不旋转）
                int dotSz = (int) (9 * d);
                int dotGap = (int) (7 * d);
                LinearLayout dots = new LinearLayout(a);
                dots.setOrientation(LinearLayout.HORIZONTAL);
                dots.setGravity(Gravity.CENTER);
                for (int i = 0; i < 3; i++) {
                    View dot = new View(a);
                    GradientDrawable dg = new GradientDrawable();
                    dg.setShape(GradientDrawable.OVAL);
                    dg.setColor(0xFF4C9AFF);
                    dot.setBackground(dg);
                    LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dotSz, dotSz);
                    if (i > 0) dl.leftMargin = dotGap;
                    dots.addView(dot, dl);
                    // 错峰脉动：每个点缩放 0.55→1→0.55，起始延迟 i*180ms
                    android.animation.ObjectAnimator sx = android.animation.ObjectAnimator.ofFloat(
                            dot, "scaleX", 0.55f, 1f, 0.55f);
                    sx.setDuration(900);
                    sx.setStartDelay(i * 180);
                    sx.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                    sx.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                    android.animation.ObjectAnimator sy = android.animation.ObjectAnimator.ofFloat(
                            dot, "scaleY", 0.55f, 1f, 0.55f);
                    sy.setDuration(900);
                    sy.setStartDelay(i * 180);
                    sy.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                    sy.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                    android.animation.AnimatorSet set = new android.animation.AnimatorSet();
                    set.playTogether(sx, sy);
                    dot.setTag(set);
                    set.start();
                }
                card.addView(dots, new LinearLayout.LayoutParams(-2, -2));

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
        cancelAnimations(card);
        decor.removeView(card);
    }

    /** 递归停掉进度卡里所有子视图上的动画，避免移除后残留（三点脉动挂在各自的 View 上）。 */
    private static void cancelAnimations(View v) {
        Object tag = v.getTag();
        if (tag instanceof android.animation.Animator) {
            ((android.animation.Animator) tag).cancel();
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) cancelAnimations(g.getChildAt(i));
        }
    }
}
