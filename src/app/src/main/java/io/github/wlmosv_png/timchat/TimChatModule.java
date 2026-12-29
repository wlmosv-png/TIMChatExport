package io.github.wlmosv_png.timchat;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;
import android.widget.Toast;

import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * TIM 聊天记录导出：LSPosed（LibXposed API 102）模块入口。
 *
 * 在 TIM 主进程 hook Application.attach 后：
 *   1. 注册广播接收器  io.github.wlmosv_png.timchat.action.EXPORT（带 cfg JSON）→ 后台跑 Exporter
 *   2. 注册广播接收器  io.github.wlmosv_png.timchat.action.ENTRY（visible 布尔）→ 开关 TIM 悬浮入口
 *   3. 安装 TIM 悬浮入口（主界面右侧小胶囊「导出」）
 */
public final class TimChatModule extends XposedModule {
    static final String TAG = "TimChat";
    static final String PKG = "com.tencent.tim";
    public static final String ACTION_EXPORT = "io.github.wlmosv_png.timchat.action.EXPORT";
    public static final String ACTION_REFRESH = "io.github.wlmosv_png.timchat.action.REFRESH";
    public static final String ACTION_ENTRY = "io.github.wlmosv_png.timchat.action.ENTRY";

    private final AtomicBoolean inited = new AtomicBoolean(false);
    private final AtomicBoolean exporting = new AtomicBoolean(false);
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private BroadcastReceiver receiver;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        try { Log.i(TAG, "module loaded, process=" + (param != null ? param.getProcessName() : "?")); } catch (Throwable ignored) {}
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (param == null || !PKG.equals(param.getPackageName())) return;
        try {
            Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            attach.setAccessible(true);
            hook(attach)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object arg = chain.getArg(0);
                            if (arg instanceof Context) init((Context) arg);
                        } catch (Throwable t) {
                            Log.e(TAG, "init failed", t);
                        }
                        return result;
                    });
            Log.i(TAG, "hooked Application.attach for " + PKG);
        } catch (Throwable t) {
            Log.e(TAG, "hook Application.attach failed", t);
        }
    }

    private void init(Context context) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        String proc = procName();
        if (!PKG.equals(proc)) {
            Log.i(TAG, "skip sub process: " + proc);
            return;
        }
        if (!inited.compareAndSet(false, true)) return;

        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || i.getAction() == null) return;
                if (ACTION_EXPORT.equals(i.getAction())) {
                    if (!exporting.compareAndSet(false, true)) {
                        Log.i(TAG, "export already running, ignore");
                        Toast.makeText(app, "正在导出中，请稍候…", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String cfg = i.getStringExtra("cfg");
                    Log.i(TAG, "export requested");
                    ExportUi.show(app, "timchat export", "完成后会弹出提示，可点右侧「导出」回来看");
                    Exporter.run(app, cfg, () -> exporting.set(false));
                } else if (ACTION_REFRESH.equals(i.getAction())) {
                    if (exporting.get() || !refreshing.compareAndSet(false, true)) {
                        Log.i(TAG, "refresh already running, ignore");
                        Toast.makeText(app, "正在同步中，请稍候…", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Log.i(TAG, "refresh requested");
                    ExportUi.show(app, "timchat sync", "只刷新列表数据，不会导出文件");
                    Exporter.refreshCache(app, () -> refreshing.set(false));
                } else if (ACTION_ENTRY.equals(i.getAction())) {
                    boolean visible = i.getBooleanExtra("visible", true);
                    TimEntry.setVisible(app, visible);
                    Log.i(TAG, "entry visible=" + visible);
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_EXPORT);
        f.addAction(ACTION_REFRESH);
        f.addAction(ACTION_ENTRY);
        try {
            app.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            try { app.registerReceiver(receiver, f); } catch (Throwable t2) { Log.e(TAG, "registerReceiver failed", t2); }
        }
        Log.i(TAG, "receiver registered in " + proc);

        // TIM 主界面的悬浮入口
        try { TimEntry.install(this, app); } catch (Throwable t) { Log.e(TAG, "TimEntry failed", t); }
    }

    private static String procName() {
        try {
            Method m = Application.class.getMethod("getProcessName");
            Object v = m.invoke(null);
            if (v instanceof String) return (String) v;
        } catch (Throwable ignored) {}
        try (FileInputStream in = new FileInputStream("/proc/self/cmdline")) {
            byte[] b = new byte[256];
            int n = in.read(b);
            if (n > 0) {
                int e = 0;
                while (e < n && b[e] != 0) e++;
                return new String(b, 0, e, "UTF-8");
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
