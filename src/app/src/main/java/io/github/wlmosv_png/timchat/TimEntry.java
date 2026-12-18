package io.github.wlmosv_png.timchat;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * TIM 里的入口：在主界面（SplashActivity）右侧挂一个可拖动的小胶囊「导出」，
 * 点一下打开「TIM 聊天记录导出」App；长按隐藏（可在 App 里重新打开）。
 * 位置会记在 TIM 的 SharedPreferences（timchat）里。
 */
final class TimEntry {
    static final String TAG = "TimChat";
    static final String HOST_ACT = "com.tencent.mobileqq.activity.SplashActivity";
    static final String MODULE_PKG = "io.github.wlmosv_png.timchat";
    private static final String TAG_VIEW = "timchat_entry";
    private static final String PREF = "timchat_entry";

    private static volatile boolean installed = false;
    private static WeakReference<Activity> lastActivity = null;
    private static WeakReference<Context> appCtx = null;

    private TimEntry() {}

    static void install(XposedInterface xi, Context app) {
        appCtx = new WeakReference<>(app);
        if (installed) return;
        installed = true;
        try {
            Method m = Activity.class.getDeclaredMethod("onResume");
            m.setAccessible(true);
            xi.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Object thiz = chain.getThisObject();
                            if (thiz instanceof Activity) {
                                Activity a = (Activity) thiz;
                                if (HOST_ACT.equals(a.getClass().getName())) {
                                    lastActivity = new WeakReference<>(a);
                                    new Handler(Looper.getMainLooper()).post(() -> attach(a));
                                }
                            }
                        } catch (Throwable ignored) {}
                        return r;
                    });
            Log.i(TAG, "TimEntry installed");
        } catch (Throwable t) {
            Log.e(TAG, "TimEntry install failed", t);
        }
    }

    /** 开关悬浮入口（App 里点开关时通过广播调用）。 */
    static void setVisible(Context app, boolean visible) {
        app.getSharedPreferences(PREF, 0).edit().putBoolean("hidden", !visible).apply();
        Activity a = lastActivity == null ? null : lastActivity.get();
        if (a != null) new Handler(Looper.getMainLooper()).post(() -> attach(a));
    }

    private static void attach(Activity a) {
        if (a == null || a.isFinishing() || a.getWindow() == null) return;
        ExportUi.attach(a);
        ViewGroup decor;
        try {
            View d = a.getWindow().getDecorView();
            if (!(d instanceof ViewGroup)) return;
            decor = (ViewGroup) d;
        } catch (Throwable t) { return; }

        Context ctx = appCtx == null ? null : appCtx.get();
        if (ctx == null) ctx = a.getApplicationContext();
        boolean hidden = ctx.getSharedPreferences(PREF, 0).getBoolean("hidden", false);
        View old = decor.findViewWithTag(TAG_VIEW);
        if (hidden) {
            if (old != null) decor.removeView(old);
            return;
        }
        if (old != null) return;

        final Activity act = a;
        final Context fctx = ctx;
        float d = a.getResources().getDisplayMetrics().density;

        TextView chip = new TextView(a);
        chip.setTag(TAG_VIEW);
        chip.setText("导出");
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setTextColor(Color.WHITE);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding((int) (12 * d), (int) (7 * d), (int) (12 * d), (int) (7 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE63B82F6);
        bg.setCornerRadius(18 * d);
        chip.setBackground(bg);
        chip.setElevation(6 * d);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        lp.rightMargin = (int) (8 * d);
        decor.addView(chip, lp);

        // 拖动 / 点击 / 长按
        final float[] down = new float[4];   // rawX rawY transX transY
        final boolean[] moved = {false};
        final Runnable[] hold = new Runnable[1];
        final Handler h = new Handler(Looper.getMainLooper());
        chip.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = ev.getRawX();
                    down[1] = ev.getRawY();
                    down[2] = v.getTranslationX();
                    down[3] = v.getTranslationY();
                    moved[0] = false;
                    hold[0] = () -> {
                        v.animate().cancel();
                        Toast.makeText(fctx, "已隐藏「导出」入口（可在导出 App 里恢复）", Toast.LENGTH_SHORT).show();
                        setVisible(fctx, false);
                    };
                    h.postDelayed(hold[0], 520);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - down[0];
                    float dy = ev.getRawY() - down[1];
                    if (Math.abs(dx) > 6 * d || Math.abs(dy) > 6 * d) {
                        moved[0] = true;
                        if (hold[0] != null) { h.removeCallbacks(hold[0]); hold[0] = null; }
                    }
                    if (moved[0]) {
                        v.setTranslationX(down[2] + dx);
                        v.setTranslationY(down[3] + dy);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (hold[0] != null) { h.removeCallbacks(hold[0]); hold[0] = null; }
                    if (!moved[0]) {
                        openModule(act, fctx);
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (hold[0] != null) { h.removeCallbacks(hold[0]); hold[0] = null; }
                    return true;
            }
            return false;
        });
    }

    private static void openModule(Activity act, Context ctx) {
        try {
            Intent li = ctx.getPackageManager().getLaunchIntentForPackage(MODULE_PKG);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                ctx.startActivity(li);
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "launch module failed", t);
        }
        try {
            Intent li = new Intent();
            li.setClassName(MODULE_PKG, MODULE_PKG + ".MainActivity");
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(li);
        } catch (Throwable t) {
            Log.w(TAG, "launch module (explicit) failed", t);
        }
    }
}
