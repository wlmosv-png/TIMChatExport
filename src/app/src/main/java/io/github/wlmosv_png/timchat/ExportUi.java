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
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF121722);
                bg.setCornerRadius(18 * d);
                bg.setStroke((int) (1 * d), 0xFF1F2735);
                card.setBackground(bg);
                card.setPadding((int) (20 * d), (int) (16 * d), (int) (20 * d), (int) (16 * d));
                card.setElevation(12 * d);

                TextView t = new TextView(a);
                t.setText(title);
                t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                t.setTextColor(0xFFE9EDF5);
                card.addView(t);

                TextView s = new TextView(a);
                s.setText(sub);
                s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                s.setTextColor(0xFF8B97AA);
                LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-2, -2);
                sp.topMargin = (int) (4 * d);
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
        if (old != null) decor.removeView(old);
    }
}
