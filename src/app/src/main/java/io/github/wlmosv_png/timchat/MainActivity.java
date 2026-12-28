package io.github.wlmosv_png.timchat;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;

/**
 * 模块界面（全部用代码搭视图，不依赖任何 support 库）：
 *   会话 —— 直接浏览 TIM 聊天记录（列表 + 气泡详情 + 多选）
 *   导出 —— 范围 / 格式 / 时间 / 内容 / 打包，一键让 TIM 进程导出
 *   关于 —— 版本、外观、TIM 悬浮入口、导出位置、缓存
 *
 * 外观走 Theme 单一出处（深/浅两套色板 + 12 档字号 + 统一圆角）；
 * 状态变化后整页重建（页面小、重建便宜，避免状态散落两处）。
 */
public class MainActivity extends Activity {

    static final String ACTION_EXPORT = "io.github.wlmosv_png.timchat.action.EXPORT";
    static final String ACTION_REFRESH = "io.github.wlmosv_png.timchat.action.REFRESH";
    static final String ACTION_ENTRY = "io.github.wlmosv_png.timchat.action.ENTRY";
    static final String ACTION_DONE = "io.github.wlmosv_png.timchat.action.DONE";
    static final String TIM_PKG = "com.tencent.tim";
    static final String TIM_ACT = "com.tencent.mobileqq.activity.SplashActivity";

    static final int[] AVATAR_TINTS = {0, 1, 2, 3, 4, 5};

    // ---------- 数据模型 ----------
    static final class ChatMeta {
        String id, name, preview;
        boolean group;
        int count;
        long minT, maxT;   // 秒
    }

    static final class MsgRow {
        long ts;
        String sender, text;
    }

    /** 一次搜索在某个会话里的命中：条数 + 第一条命中的消息（用于预览与跳转）。 */
    static final class Hit {
        int count;
        long ts;
        String sender, text;
    }

    // ---------- 状态 ----------
    private FrameLayout root;
    private LinearLayout pageHost;
    private final TextView[] tabViews = new TextView[3];
    private final View[] tabDots = new View[3];
    private int tab = 0;

    private final ArrayList<ChatMeta> chats = new ArrayList<>();
    private final ArrayList<ChatMeta> shown = new ArrayList<>();
    private final HashSet<String> selected = new HashSet<>();
    private boolean selMode = false;
    private String search = "";
    private final HashMap<String, Hit> searchHits = new HashMap<>();
    private int searchSeq = 0;
    private String searchInfo = "";
    private TextView searchStatus;

    private ChatMeta detailChat = null;
    private long detailJumpTs = 0;     // 从搜索结果进入详情时，定位到这条消息
    private final ArrayList<MsgRow> detailRows = new ArrayList<>();
    private int detailLimit = 2000;
    private boolean detailTruncated = false;
    private int detailTotal = 0;

    private final LinkedHashSet<String> fmtSel = new LinkedHashSet<>();
    private String rangeSel = "all";
    private String typeSel = "all";
    private boolean zipSel = false;
    private boolean entryVisible = true;
    private int themeMode = 0;

    private TextView exportStatus;
    private long exportStartedAt = 0;
    private String lastResult = "";
    private boolean lastResultOk = true;
    private long lastResultAt = 0;

    // ---- 会话列表实时刷新 ----
    private boolean refreshing = false;          // 正在请求 TIM 同步列表
    private int lastChatCount = -1;              // 上次会话数，用于识别"来了新会话"
    private TextView headSub;                    // 页头副标题（列表数据变了要跟着更新）
    private TextView syncStatus;                 // 列表页的同步状态行
    private View syncIcon;                       // 同步按钮的刷新图标（同步中脉动）
    private View syncBar;                        // 同步中的流动进度条
    private boolean polling = false;             // 列表页可见时轮询 chats.tsv 变化
    private long lastChatsMtime = -1;
    private final Runnable pollRunnable = new Runnable() {
        @Override public void run() {
            if (!polling || tab != 0 || detailChat != null) { polling = false; return; }
            File f = new File(ViewSinkProvider.viewDir(MainActivity.this), "chats.tsv");
            long m = f.exists() ? f.lastModified() : -1;
            if (m != lastChatsMtime) {
                lastChatsMtime = m;
                if (m > 0) onDataReady();
            }
            mainH.postDelayed(this, 4000);
        }
    };
    private final Runnable syncTimeout = new Runnable() {
        @Override public void run() {
            if (refreshing) {
                refreshing = false;
                stopSyncUi();
                toast("同步超时：TIM 可能没有在运行，请稍后重试");
            }
        }
    };

    private SharedPreferences prefs;
    private BroadcastReceiver doneReceiver;
    private final Handler mainH = new Handler(Looper.getMainLooper());

    // ============================================================
    // 基础工具
    // ============================================================
    private int dp(float v) { return Theme.dp(this, v); }

    private TextView tv(String text, float sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (tf != null) t.setTypeface(tf);
        return t;
    }

    private TextView body(String text, int color) {
        return tv(text, Theme.FS_BODY, color, null);
    }

    private LinearLayout.LayoutParams lp(int w, int h, int weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.weight = weight;
        return p;
    }

    private LinearLayout.LayoutParams gap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }

    /** 卡片：卡底 + 极淡描边 + 16dp 圆角。 */
    private LinearLayout card() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(Theme.roundStroked(Theme.card(this), Theme.edgeOn(this, Theme.card(this)),
                dp(Theme.RADIUS_CARD), dp(1)));
        v.setPadding(dp(16), dp(14), dp(16), dp(14));
        return v;
    }

    /** 小节标签：▍ + 强调色等宽粗体（TGAutoSign 同款）。 */
    private LinearLayout sectionLabel(String text) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        View bar = new View(this);
        bar.setBackgroundColor(Theme.accent(this));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(3), dp(12));
        blp.rightMargin = dp(7);
        row.addView(bar, blp);
        TextView t = tv(text, Theme.FS_SMALL, Theme.accent(this), Theme.monoBold());
        t.setLetterSpacing(0.08f);
        row.addView(t);
        return row;
    }

    /** 小节标题行（带上下外边距）。 */
    private LinearLayout section(String text) {
        LinearLayout row = sectionLabel(text);
        LinearLayout w = new LinearLayout(this);
        w.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(18);
        p.bottomMargin = dp(8);
        w.setLayoutParams(p);
        w.addView(row);
        return w;
    }

    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(Theme.lineOn(this, Theme.card(this)));
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    /** 可选中的胶囊（格式 / 时间 / 内容）：选中 = 强调色底 + 强调色描边 + 强调色字。 */
    private TextView chip(String text, boolean on, Runnable onClick) {
        final TextView c = new TextView(this);
        c.setText(text);
        c.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_BODY);
        c.setGravity(Gravity.CENTER);
        c.setTypeface(on ? Theme.medium() : Typeface.DEFAULT);
        c.setTextColor(on ? Theme.accent(this) : Theme.muted(this));
        c.setPadding(dp(13), dp(8), dp(13), dp(8));
        c.setBackground(Theme.chipBg(this, on, dp(Theme.RADIUS_CHIP)));
        c.setOnClickListener(v -> onClick.run());
        return c;
    }

    /** 统一语义按钮：主操作（实心强调色）/ 次操作（描边）/ 危险（克制的红）。 */
    private Button actionButton(String label, int kind) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_ACTION);
        b.setTypeface(Theme.medium());
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        float r = dp(Theme.RADIUS_BTN);
        if (kind == 0) {
            b.setTextColor(Theme.onAccent(this));
            b.setBackground(Theme.ripple(Theme.accent(this), 0, r, 0));
        } else if (kind == 2) {
            b.setTextColor(Theme.pink(this));
            b.setBackground(Theme.ripple(Theme.over(Theme.card(this), Theme.withAlpha(Theme.pink(this), 0x1A)),
                    Theme.withAlpha(Theme.pink(this), 0x55), r, dp(1)));
        } else {
            b.setTextColor(Theme.txt(this));
            b.setBackground(Theme.ripple(Theme.inset(this), Theme.lineOn(this, Theme.inset(this)), r, dp(1)));
        }
        return b;
    }

    /** 矢量刷新图标：圆弧 + 箭头，替代字体里的 ⟳ 字符（不同 ROM 字体下大小、位置不一致，容易显得歪）。 */
    private View refreshIcon(final int color) {
        final float stroke = dp(1.5f);
        final float rad = dp(5.6f);
        final float arm = dp(2.6f);
        return new View(this) {
            final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
            final RectF oval = new RectF();
            {
                pen.setColor(color);
                pen.setStyle(Paint.Style.STROKE);
                pen.setStrokeCap(Paint.Cap.ROUND);
                pen.setStrokeJoin(Paint.Join.ROUND);
                pen.setStrokeWidth(stroke);
            }
            @Override
            protected void onDraw(Canvas c) {
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                oval.set(cx - rad, cy - rad, cx + rad, cy + rad);
                // 缺口留在右侧：从 40° 顺时针扫 300° 到 340°（终点在右上）
                c.drawArc(oval, 40, 300, false, pen);
                // 箭头在弧线终点，沿顺时针切线方向展开两条回臂
                double t = Math.toRadians(340);
                float px = (float) (cx + rad * Math.cos(t));
                float py = (float) (cy + rad * Math.sin(t));
                float tx = (float) -Math.sin(t), ty = (float) Math.cos(t);
                for (int s = -1; s <= 1; s += 2) {
                    double a = Math.toRadians(150 * s);
                    float dx = (float) (tx * Math.cos(a) - ty * Math.sin(a));
                    float dy = (float) (tx * Math.sin(a) + ty * Math.cos(a));
                    c.drawLine(px, py, px + dx * arm, py + dy * arm, pen);
                }
            }
        };
    }

    /** 小号纯文字操作（「重选」「导出此会话」这类）。 */
    private TextView textAction(String text, int color) {
        TextView t = tv(text, Theme.FS_BODY, color, Theme.medium());
        t.setPadding(dp(8), dp(6), dp(4), dp(6));
        t.setOnClickListener(null);
        return t;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** 用系统浏览器打开一个外部链接（失败就提示并把地址复制到剪贴板）。 */
    private void openUrl(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("链接", url));
                toast("已复制链接：" + url);
            } catch (Throwable ignored) {
                toast(url);
            }
        }
    }

    // ============================================================
    // 生命周期
    // ============================================================
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("ui", 0);
        restorePrefs();
        Theme.mode = themeMode;
        ensureProvider();
        loadChats();

        root = new FrameLayout(this);
        root.setBackgroundColor(Theme.bg(this));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setFitsSystemWindows(false);
        pageHost = new LinearLayout(this);
        pageHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(pageHost, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        applyInsets();

        doneReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (i == null || !ACTION_DONE.equals(i.getAction())) return;
                boolean ok = i.getBooleanExtra("ok", false);
                String msg = i.getStringExtra("msg");
                if (msg == null) msg = "";
                if ("refresh".equals(i.getStringExtra("type"))) {
                    // 列表同步完成：清状态、刷新列表，不碰导出页的「上次导出」记录
                    refreshing = false;
                    mainH.removeCallbacks(syncTimeout);
                    stopSyncUi();
                    onDataReady();
                    toast(msg);
                    return;
                }
                exportStartedAt = 0;
                lastResult = msg;
                lastResultOk = ok;
                lastResultAt = System.currentTimeMillis();
                prefs.edit().putString("lastResult", lastResult)
                        .putBoolean("lastResultOk", ok).putLong("lastResultAt", lastResultAt).apply();
                if (tab == 1) showTab(1);
                if (ok) onDataReady();
            }
        };
        IntentFilter df = new IntentFilter(ACTION_DONE);
        try { registerReceiver(doneReceiver, df, Context.RECEIVER_EXPORTED); }
        catch (Throwable t) { registerReceiver(doneReceiver, df); }

        showTab(0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensureProvider();
        // 数据就绪即刷新当前界面：列表页只换适配器（不重建、不丢搜索焦点）
        onDataReady();
        if (tab == 0 && detailChat == null) startPolling();
        applyChrome();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        showTab(tab);
        applyChrome();
    }

    @Override
    public void onBackPressed() {
        if (detailChat != null) {
            detailChat = null;
            showTab(0);
            return;
        }
        if (tab != 0) {
            showTab(0);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        polling = false;
        mainH.removeCallbacks(pollRunnable);
        mainH.removeCallbacks(syncTimeout);
        try { if (doneReceiver != null) unregisterReceiver(doneReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void applyInsets() {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b2;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sb = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                l = sb.left; t = sb.top; r = sb.right; b2 = sb.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b2 = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b2);
            return insets;
        });
    }

    /** 状态栏 / 导航栏底色与图标明暗跟着主题走。 */
    @SuppressWarnings("deprecation")
    private void applyChrome() {
        try {
            Window w = getWindow();
            int bg = Theme.bg(this);
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            View dv = w.getDecorView();
            int flags = dv.getSystemUiVisibility();
            int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) light |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            if (Theme.dark(this)) flags &= ~light;
            else flags |= light;
            dv.setSystemUiVisibility(flags);
            root.setBackgroundColor(bg);
        } catch (Throwable ignored) {}
    }

    private void restorePrefs() {
        fmtSel.clear();
        String f = prefs.getString("formats", "txt,html,md,json");
        for (String s : f.split(",")) if (!s.isEmpty()) fmtSel.add(s);
        if (fmtSel.isEmpty()) fmtSel.addAll(Arrays.asList("txt", "html", "md", "json"));
        rangeSel = prefs.getString("range", "all");
        typeSel = prefs.getString("types", "all");
        zipSel = prefs.getBoolean("zip", false);
        entryVisible = prefs.getBoolean("entryVisible", true);
        themeMode = prefs.getInt("themeMode", 0);
        lastResult = prefs.getString("lastResult", "");
        lastResultOk = prefs.getBoolean("lastResultOk", true);
        lastResultAt = prefs.getLong("lastResultAt", 0);
    }

    private void savePrefs() {
        prefs.edit()
                .putString("formats", TextUtils.join(",", fmtSel))
                .putString("range", rangeSel)
                .putString("types", typeSel)
                .putBoolean("zip", zipSel)
                .putBoolean("entryVisible", entryVisible)
                .putInt("themeMode", themeMode)
                .apply();
    }

    // ============================================================
    // 数据加载
    // ============================================================
    private void loadChats() {
        chats.clear();
        File f = new File(ViewSinkProvider.viewDir(this), "chats.tsv");
        if (!f.exists()) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", 7);
                if (p.length < 7) continue;
                ChatMeta c = new ChatMeta();
                c.id = p[0];
                c.group = "1".equals(p[1]);
                c.name = tsvUn(p[2]);
                c.count = parseInt(p[3]);
                c.minT = parseLong(p[4]);
                c.maxT = parseLong(p[5]);
                c.preview = tsvUn(p[6]);
                chats.add(c);
            }
        } catch (Throwable ignored) {}
        chats.sort((a, b) -> Long.compare(b.maxT, a.maxT));
        lastChatsMtime = f.exists() ? f.lastModified() : -1;
    }

    /**
     * 数据就绪：重读会话索引，并让当前界面立刻反映最新数据。
     * 列表页只换适配器（不重建页面、不丢搜索焦点）；若之前是空态卡片而现在有数据了，
     * 才整页重建一次，把列表托出来。
     */
    private void onDataReady() {
        int prevCount = lastChatCount;
        loadChats();
        applyFilter();
        refreshListOnly();
        updateHeadSub();
        lastChatCount = chats.size();
        if (tab == 0 && detailChat == null) {
            if (!chats.isEmpty() && !hasListView()) {
                showTab(0);
            } else if (chats.size() > prevCount && lastChatCount >= 0) {
                // 有新会话进来，滚到顶部，让用户立刻看到最新的
                View p = pageHost.getChildAt(pageHost.getChildCount() - 1);
                if (p instanceof LinearLayout) {
                    LinearLayout v = (LinearLayout) p;
                    for (int i = 0; i < v.getChildCount(); i++) {
                        if (v.getChildAt(i) instanceof ListView) {
                            ((ListView) v.getChildAt(i)).setSelection(0);
                            break;
                        }
                    }
                }
            }
        }
    }

    private boolean hasListView() {
        View p = pageHost.getChildAt(pageHost.getChildCount() - 1);
        if (p instanceof LinearLayout) {
            LinearLayout v = (LinearLayout) p;
            for (int i = 0; i < v.getChildCount(); i++) {
                if (v.getChildAt(i) instanceof ListView) return true;
            }
        }
        return false;
    }

    /** 列表数据变了，页头副标题跟着改（不重建页面）。 */
    private void updateHeadSub() {
        if (headSub == null || tab != 0 || detailChat != null) return;
        headSub.setText(chats.isEmpty() ? "还没有数据"
                : chats.size() + " 个会话 · " + fmtCount(totalMsgs()) + " 条消息");
    }

    private void startPolling() {
        if (polling) return;
        polling = true;
        mainH.removeCallbacks(pollRunnable);
        mainH.postDelayed(pollRunnable, 1500);
    }

    private void stopPolling() {
        polling = false;
        mainH.removeCallbacks(pollRunnable);
    }

    private boolean isTimRunning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            for (ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) {
                if (TIM_PKG.equals(p.processName)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * 主动唤醒本 App 的 ContentProvider。App 刚启动、或长期未使用时 provider 可能处于
     * stopped 态，此时 TIM 写查看缓存会失败。用一次只读探测把 provider 进程拉起
     * （文件不存在抛异常也无妨，进程已被调起即完成唤醒，且不破坏任何数据）。
     */
    private void ensureProvider() {
        try {
            Uri u = Uri.parse("content://" + ViewSinkProvider.AUTHORITY + "/chats.tsv");
            try (java.io.InputStream in = getContentResolver().openInputStream(u)) {
                if (in != null) in.close();
            } catch (java.io.FileNotFoundException ignored) {
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 让 TIM 重新生成「应用内查看」缓存（只刷新列表数据，不写导出文件）。
     * TIM 在后台会被 ColorOS 冻结 → 没在跑就先把 TIM 拉回前台再发广播。
     * 结果通过 DONE(type=refresh) 回到 doneReceiver，再 onDataReady() 刷新界面。
     */
    private void syncFromTim() {
        if (refreshing) {
            toast("正在同步中，稍候…");
            return;
        }
        refreshing = true;
        startSyncUi();
        final Intent i = new Intent(ACTION_REFRESH);
        i.setPackage(TIM_PKG);
        if (isTimRunning()) {
            try { sendBroadcast(i); } catch (Throwable ignored) {}
            toast("已通知 TIM 同步聊天列表");
        } else {
            try {
                Intent li = new Intent();
                li.setComponent(new ComponentName(TIM_PKG, TIM_ACT));
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT);
                startActivity(li);
                mainH.postDelayed(() -> {
                    try { sendBroadcast(i); } catch (Throwable ignored) {}
                }, 800);
                toast("正在拉起 TIM 并同步…");
            } catch (Throwable t) {
                refreshing = false;
                stopSyncUi();
                toast("无法打开 TIM，请手动启动后再同步");
                return;
            }
        }
        mainH.removeCallbacks(syncTimeout);
        mainH.postDelayed(syncTimeout, 30000);
    }

    /** 同步状态：按钮图标转起来 + 列表页状态行显示「正在同步…」。 */
    /**
     * 同步中状态：徽章做「呼吸」脉动（缩放+透明度），下方的流动进度条跑起来表示进行中。
     * 刻意不用旋转——转圈既廉价又容易显得在乱转；脉动更克制、有质感。
     */
    private void startSyncUi() {
        if (syncIcon != null) {
            // 呼吸脉动：缩放 1→0.86→1，同时透明度微变，循环往复
            android.animation.ObjectAnimator sc = android.animation.ObjectAnimator.ofFloat(
                    syncIcon, "scaleX", 1f, 0.86f, 1f);
            sc.setDuration(1100);
            sc.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            sc.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
            android.animation.ObjectAnimator scY = android.animation.ObjectAnimator.ofFloat(
                    syncIcon, "scaleY", 1f, 0.86f, 1f);
            scY.setDuration(1100);
            scY.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            scY.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
            android.animation.AnimatorSet set = new android.animation.AnimatorSet();
            set.playTogether(sc, scY);
            syncIcon.setTag(set);
            set.start();
        }
        if (syncBar != null) {
            syncBar.setVisibility(View.VISIBLE);
            startBarFlow(syncBar);
        }
        if (syncStatus != null) {
            syncStatus.setVisibility(View.VISIBLE);
            syncStatus.setText("正在同步 TIM 聊天列表…");
        }
    }

    private void stopSyncUi() {
        if (syncIcon != null) {
            Object tag = syncIcon.getTag();
            if (tag instanceof android.animation.Animator) {
                ((android.animation.Animator) tag).cancel();
            }
            syncIcon.setScaleX(1f);
            syncIcon.setScaleY(1f);
        }
        if (syncBar != null) {
            syncBar.setVisibility(View.GONE);
            stopBarFlow(syncBar);
        }
        if (syncStatus != null) {
            syncStatus.setVisibility(View.GONE);
        }
    }

    /** 流动进度条：一根强调色短条从左滑到右，循环（纯平移，不旋转）。 */
    private void startBarFlow(final View track) {
        final View thumb = (View) track.getTag();
        if (thumb == null) return;
        track.post(() -> {
            float w = track.getWidth();
            if (w <= 0) return;
            float tw = thumb.getWidth() > 0 ? thumb.getWidth() : dp(28);
            android.animation.ObjectAnimator an = android.animation.ObjectAnimator.ofFloat(
                    thumb, "translationX", -tw, w);
            an.setDuration(1000);
            an.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            an.setInterpolator(new android.view.animation.LinearInterpolator());
            thumb.setTag(an);
            an.start();
        });
    }

    private void stopBarFlow(final View track) {
        Object thumb = track.getTag();
        if (thumb instanceof View) {
            Object tag = ((View) thumb).getTag();
            if (tag instanceof android.animation.Animator) {
                ((android.animation.Animator) tag).cancel();
            }
            ((View) thumb).setTranslationX(0f);
        }
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return 0; }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Throwable t) { return 0; }
    }

    private static String tsvUn(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 't') b.append('\t');
                else if (n == 'n') b.append('\n');
                else if (n == 'r') b.append('\r');
                else if (n == '\\') b.append('\\');
                else { b.append('\\'); b.append(n); }
            } else b.append(c);
        }
        return b.toString();
    }

    private ArrayList<MsgRow> loadMessages(ChatMeta chat, int limit) {
        ArrayList<MsgRow> out = new ArrayList<>();
        File f = new File(ViewSinkProvider.viewDir(this), ViewSinkProvider.chatFileName(chat.id));
        detailTruncated = false;
        detailTotal = 0;
        if (!f.exists()) return out;
        ArrayDeque<MsgRow> q = new ArrayDeque<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", 3);
                if (p.length < 3) continue;
                detailTotal++;
                MsgRow m = new MsgRow();
                m.ts = parseLong(p[0]);
                m.sender = tsvUn(p[1]);
                m.text = tsvUn(p[2]);
                q.addLast(m);
                if (limit > 0 && q.size() > limit) { q.removeFirst(); detailTruncated = true; }
            }
        } catch (Throwable ignored) {}
        out.addAll(q);
        return out;
    }

    private long totalMsgs() {
        long n = 0;
        for (ChatMeta c : chats) n += c.count;
        return n;
    }

    private long selectedMsgs() {
        long n = 0;
        for (ChatMeta c : chats) if (selected.contains(c.id)) n += c.count;
        return n;
    }

    // ============================================================
    // 页面骨架：标题 + 顶部胶囊页签 + 内容
    // ============================================================
    private void showTab(int t) {
        tab = t;
        if (t != 0) detailChat = null;
        exportStatus = null;
        syncStatus = null;
        syncIcon = null;
        if (syncBar != null) stopBarFlow(syncBar);
        syncBar = null;
        headSub = null;
        if (t == 0 && detailChat == null) startPolling(); else stopPolling();
        applyChrome();
        pageHost.removeAllViews();

        // 顶部：标题 / 副标题 / 页签
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(20), dp(14), dp(20), dp(10));

        String title, sub;
        if (t == 0 && detailChat != null) {
            title = detailChat.name;
            sub = (detailChat.group ? "群聊" : "私聊") + " · " + fmtCount(detailChat.count) + " 条消息";
        } else if (t == 0) {
            title = "会话";
            sub = chats.isEmpty() ? "还没有数据" : chats.size() + " 个会话 · " + fmtCount(totalMsgs()) + " 条消息";
        } else if (t == 1) {
            title = "导出";
            sub = "选好范围与格式，导出到 Download/TIMChatExport/";
        } else {
            title = "关于";
            sub = "TIM 聊天记录导出 · LSPosed 模块";
        }
        head.addView(tv(title, Theme.FS_HERO, Theme.txt(this), Theme.medium()));
        TextView st = tv(sub, Theme.FS_BODY, Theme.faint(this), null);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-1, -2);
        stp.topMargin = dp(3);
        head.addView(st, stp);
        if (t == 0 && detailChat == null) headSub = st;

        // 页签（等宽三枚胶囊）
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.topMargin = dp(14);
        String[] names = {"会话", "导出", "关于"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tvTab = new TextView(this);
            boolean on = (i == t);
            String label = names[i];
            if (i == 1 && !selected.isEmpty()) label = "导出 · " + selected.size();
            tvTab.setText(label);
            tvTab.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_BODY);
            tvTab.setGravity(Gravity.CENTER);
            tvTab.setTypeface(on ? Theme.medium() : Typeface.DEFAULT);
            tvTab.setTextColor(on ? Theme.onAccent(this) : Theme.muted(this));
            tvTab.setPadding(dp(6), dp(10), dp(6), dp(10));
            float r = dp(Theme.RADIUS_CHIP);
            if (on) tvTab.setBackground(Theme.ripple(Theme.accent(this), 0, r, 0));
            else tvTab.setBackground(Theme.ripple(Theme.card(this), Theme.edgeOn(this, Theme.card(this)), r, dp(1)));
            tvTab.setOnClickListener(v -> {
                if (idx != tab) showTab(idx);
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) p.leftMargin = dp(8);
            tabs.addView(tvTab, p);
            tabViews[i] = tvTab;
        }
        head.addView(tabs, tp);

        pageHost.addView(head);

        View page;
        if (t == 0) page = detailChat != null ? buildDetailPage() : buildChatsPage();
        else if (t == 1) page = buildExportPage();
        else page = buildAboutPage();
        pageHost.addView(page, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    // ============================================================
    // 页：会话列表
    // ============================================================
    private void applyFilter() {
        shown.clear();
        String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            shown.addAll(chats);
            return;
        }
        for (ChatMeta c : chats) {
            Hit h = searchHits.get(c.id);
            boolean msgHit = h != null && h.count > 0;
            boolean nameHit = c.name.toLowerCase(Locale.ROOT).contains(q)
                    || (c.preview != null && c.preview.toLowerCase(Locale.ROOT).contains(q));
            if (msgHit || nameHit) shown.add(c);
        }
        // 命中消息的排前面（按命中条数），其余保持原顺序（最近活跃）
        Collections.sort(shown, (a, b) -> {
            int ha = hitsOf(a), hb = hitsOf(b);
            if (ha != hb) return Integer.compare(hb, ha);
            return Long.compare(b.maxT, a.maxT);
        });
    }

    private int hitsOf(ChatMeta c) {
        Hit h = searchHits.get(c.id);
        return h == null ? 0 : h.count;
    }

    private View buildChatsPage() {
        applyFilter();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);

        if (chats.isEmpty()) {
            LinearLayout box = card();
            box.setPadding(dp(20), dp(20), dp(20), dp(18));
            LinearLayout.LayoutParams bp = gap(20, 10, 20, 0);
            box.setLayoutParams(bp);
            TextView big = tv("还没有会话数据", Theme.FS_DISPLAY, Theme.txt(this), Theme.medium());
            box.addView(big);
            TextView hint = body("点下面的按钮，让 TIM 把最新的聊天列表同步过来。\n只刷新列表数据，不会导出任何文件。", Theme.muted(this));
            hint.setLineSpacing(dp(4), 1.25f);
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, -2);
            hp.topMargin = dp(8);
            box.addView(hint, hp);
            Button go = actionButton("同步 TIM 聊天列表", 0);
            LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-1, Theme.boxPx(this, 46));
            gp.topMargin = dp(16);
            go.setOnClickListener(x -> syncFromTim());
            box.addView(go, gp);
            syncStatus = tv("正在同步 TIM 聊天列表…", Theme.FS_SMALL, Theme.muted(this), null);
            syncStatus.setVisibility(refreshing ? View.VISIBLE : View.GONE);
            syncStatus.setPadding(0, dp(10), 0, 0);
            box.addView(syncStatus);
            if (refreshing) startSyncUi();
            v.addView(box);
            return v;
        }

        // 搜索
        EditText et = new EditText(this);
        et.setHint("搜索会话或消息内容");
        et.setHintTextColor(Theme.faint(this));
        et.setTextColor(Theme.txt(this));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_BODY);
        et.setSingleLine(true);
        et.setBackground(Theme.roundStroked(Theme.inset(this), Theme.lineOn(this, Theme.inset(this)),
                dp(Theme.RADIUS_CHIP), dp(1)));
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        et.setText(search);
        LinearLayout.LayoutParams elp = gap(16, 4, 16, 4);
        v.addView(et, elp);

        searchStatus = tv("", Theme.FS_SMALL, Theme.muted(this), null);
        searchStatus.setPadding(dp(20), dp(2), dp(20), dp(2));
        searchStatus.setVisibility(View.GONE);
        v.addView(searchStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateSearchStatus();
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                onSearchChanged(s.toString());
            }
        });

        // 选择工具条
        if (selMode) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(dp(16), dp(8), dp(16), dp(2));
            TextView cnt = tv("已选 " + selected.size() + " 个", Theme.FS_BODY, Theme.accent(this), Theme.medium());
            bar.addView(cnt, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            TextView all = chip("全选", false, () -> { for (ChatMeta c : shown) selected.add(c.id); showTab(0); });
            bar.addView(all);
            TextView clr = chip("清空", false, () -> { selected.clear(); showTab(0); });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
            clp.leftMargin = dp(6);
            bar.addView(clr, clp);
            TextView go = chip("导出所选", true, () -> { selMode = false; showTab(1); });
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-2, -2);
            glp.leftMargin = dp(6);
            bar.addView(go, glp);
            v.addView(bar);
        } else {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(dp(20), dp(6), dp(14), dp(2));
            TextView tip = tv("点会话看记录 · 长按复制消息", Theme.FS_SMALL, Theme.faint(this), null);
            bar.addView(tip, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            // 同步：让 TIM 重新生成查看缓存（只刷列表，不导出文件）——浅强调色胶囊 + 矢量刷新图标
            LinearLayout syncBtn = new LinearLayout(this);
            syncBtn.setOrientation(LinearLayout.HORIZONTAL);
            syncBtn.setGravity(Gravity.CENTER);
            syncBtn.setPadding(dp(11), dp(8), dp(12), dp(8));
            syncBtn.setBackground(Theme.ripple(Theme.accentBg(this), Theme.withAlpha(Theme.accent(this), 0x88),
                    dp(Theme.RADIUS_CHIP), dp(1)));
            syncIcon = refreshIcon(Theme.accent(this));
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(dp(16), dp(16));
            bl.rightMargin = dp(6);
            syncBtn.addView(syncIcon, bl);
            syncBtn.addView(tv("同步", Theme.FS_BODY, Theme.accent(this), Theme.medium()));
            syncBtn.setOnClickListener(x -> syncFromTim());
            bar.addView(syncBtn);
            TextView sel = chip("选择", false, () -> { selMode = true; showTab(0); });
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-2, -2);
            sl.leftMargin = dp(6);
            bar.addView(sel, sl);
            v.addView(bar);
        }

        // 同步状态行（同步进行中才显示）
        syncStatus = tv("正在同步 TIM 聊天列表…", Theme.FS_SMALL, Theme.muted(this), Theme.medium());
        syncStatus.setPadding(dp(20), dp(4), dp(20), dp(2));
        syncStatus.setVisibility(refreshing ? View.VISIBLE : View.GONE);
        v.addView(syncStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 流动进度条：强调色短条从左滑到右（纯平移，不旋转）
        FrameLayout barTrack = new FrameLayout(this);
        barTrack.setBackground(Theme.round(Theme.inset(this), dp(2)));
        barTrack.setClipChildren(true);
        View barThumb = new View(this);
        int thumbW = Theme.boxPx(this, 30);
        barThumb.setBackground(Theme.round(Theme.accent(this), dp(2)));
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(thumbW, dp(3));
        barThumb.setLayoutParams(tl);
        barTrack.addView(barThumb);
        barTrack.setTag(barThumb);
        syncBar = barTrack;
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, dp(3));
        bp.leftMargin = dp(20);
        bp.rightMargin = dp(20);
        bp.bottomMargin = dp(6);
        barTrack.setVisibility(refreshing ? View.VISIBLE : View.GONE);
        v.addView(barTrack, bp);
        if (refreshing) startSyncUi();

        ListView lv = new ListView(this);
        lv.setId(android.R.id.list);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setVerticalScrollBarEnabled(false);
        lv.setClipToPadding(false);
        lv.setPadding(dp(16), dp(6), dp(16), dp(16));
        lv.setAdapter(new ChatAdapter());
        lv.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= shown.size()) return;
            ChatMeta c = shown.get(pos);
            if (selMode) {
                if (selected.contains(c.id)) selected.remove(c.id); else selected.add(c.id);
                showTab(0);
            } else {
                detailChat = c;
                Hit h = search.trim().isEmpty() ? null : searchHits.get(c.id);
                detailJumpTs = (h != null && h.count > 0) ? h.ts : 0;
                detailLimit = detailJumpTs > 0 ? 0 : 2000;
                showTab(0);
            }
        });
        v.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return v;
    }

    // ============================================================
    // 搜索：会话名 / 预览即时过滤 + 消息内容后台全文扫描（读查看缓存 TSV）
    // ============================================================
    private void onSearchChanged(final String raw) {
        search = raw == null ? "" : raw;
        final String q = search.trim();
        final int seq = ++searchSeq;
        if (q.isEmpty()) {
            searchHits.clear();
            searchInfo = "";
            applyFilter();
            refreshListOnly();
            updateSearchStatus();
            return;
        }
        applyFilter();                       // 名字 / 预览命中先出来
        searchInfo = "正在搜索消息…";
        refreshListOnly();
        updateSearchStatus();
        mainH.postDelayed(() -> {
            if (seq != searchSeq) return;
            runSearch(q, seq);
        }, 180);
    }

    private void updateSearchStatus() {
        if (searchStatus == null) return;
        if (searchInfo == null || searchInfo.isEmpty()) {
            searchStatus.setVisibility(View.GONE);
            return;
        }
        searchStatus.setVisibility(View.VISIBLE);
        searchStatus.setText(searchInfo);
        searchStatus.setTextColor(Theme.muted(this));
    }

    /** 后台线程扫描全部会话的查看缓存（chat_*.tsv，每行 ts\tsender\ttext）。 */
    private void runSearch(final String qRaw, final int seq) {
        final String qLow = qRaw.toLowerCase(Locale.ROOT);
        final boolean ascii = isAscii(qRaw);
        Thread t = new Thread(() -> {
            final HashMap<String, Hit> out = new HashMap<>();
            long total = 0;
            for (ChatMeta c : chats) {
                if (seq != searchSeq) return;
                File f = new File(ViewSinkProvider.viewDir(MainActivity.this), ViewSinkProvider.chatFileName(c.id));
                if (!f.isFile()) continue;
                Hit h = new Hit();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        int p1 = line.indexOf('\t');
                        if (p1 < 0) continue;
                        int p2 = line.indexOf('\t', p1 + 1);
                        if (p2 < 0) continue;
                        String text = line.substring(p2 + 1);
                        boolean hit = text.contains(qRaw) || (ascii && text.toLowerCase(Locale.ROOT).contains(qLow));
                        if (!hit) continue;
                        h.count++;
                        if (h.text == null) {
                            h.ts = parseLong(line.substring(0, p1));
                            h.sender = tsvUn(line.substring(p1 + 1, p2));
                            h.text = tsvUn(text);
                        }
                    }
                } catch (Throwable ignored) {}
                if (h.count > 0) { out.put(c.id, h); total += h.count; }
            }
            final long ftotal = total;
            final HashMap<String, Hit> fout = out;
            mainH.post(() -> {
                if (seq != searchSeq) return;
                searchHits.clear();
                searchHits.putAll(fout);
                if (ftotal > 0) {
                    searchInfo = "找到 " + ftotal + " 条消息，分布在 " + fout.size() + " 个会话 · 点进去会跳到匹配处";
                } else {
                    searchInfo = "没有找到匹配的消息";
                }
                applyFilter();
                refreshListOnly();
                updateSearchStatus();
            });
        }, "timchat-search");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= 128) return false;
        return true;
    }

    /** 命中消息的预览片段：截前后一点上下文。 */
    private static String hitSnippet(String text, String q) {
        if (text == null) return "";
        String t = text.replace('\n', ' ');
        if (t.length() <= 54) return t;
        int at = t.indexOf(q);
        if (at < 0) at = t.toLowerCase(Locale.ROOT).indexOf(q.toLowerCase(Locale.ROOT));
        if (at < 0) return t.substring(0, 54) + "…";
        int st = Math.max(0, at - 14);
        int en = Math.min(t.length(), st + 54);
        return (st > 0 ? "…" : "") + t.substring(st, en) + (en < t.length() ? "…" : "");
    }

    /** 搜索时只换适配器，不重建整个页面（保住输入焦点）。 */
    private void refreshListOnly() {
        View p = pageHost.getChildAt(pageHost.getChildCount() - 1);
        if (p instanceof LinearLayout) {
            LinearLayout v = (LinearLayout) p;
            for (int i = 0; i < v.getChildCount(); i++) {
                View ch = v.getChildAt(i);
                if (ch instanceof ListView) {
                    ((ListView) ch).setAdapter(new ChatAdapter());
                    break;
                }
            }
        }
    }

    private final class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            ChatMeta c = shown.get(pos);
            boolean sel = selected.contains(c.id);
            String qNow = search == null ? "" : search.trim();
            Hit hit = qNow.isEmpty() ? null : searchHits.get(c.id);
            if (hit != null && hit.count <= 0) hit = null;

            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(0, 0, 0, dp(8));

            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(11), dp(12), dp(11));
            if (sel) {
                row.setBackground(Theme.roundStroked(Theme.accentBg(MainActivity.this),
                        Theme.withAlpha(Theme.accent(MainActivity.this), 0xCC), dp(14), dp(1.5f)));
            } else {
                row.setBackground(Theme.roundStroked(Theme.card(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)), dp(14), dp(1)));
            }

            // 头像：首字 + 主题色系渐变圆（轻微描边，从背景里托出来）
            TextView av = new TextView(MainActivity.this);
            String ch0 = c.name.isEmpty() ? "?" : c.name.substring(0, 1);
            av.setText(ch0);
            av.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            av.setTypeface(Theme.medium());
            av.setTextColor(Color.WHITE);
            av.setGravity(Gravity.CENTER);
            av.setBackground(Theme.avatar(MainActivity.this, c.name, c.group));
            av.setIncludeFontPadding(false);
            int avSz = Theme.boxPx(MainActivity.this, 44);
            LinearLayout.LayoutParams avp = new LinearLayout.LayoutParams(avSz, avSz);
            avp.rightMargin = dp(12);
            row.addView(av, avp);

            // 中间：名字 + 群标 + 预览
            LinearLayout mid = new LinearLayout(MainActivity.this);
            mid.setOrientation(LinearLayout.VERTICAL);
            LinearLayout nameRow = new LinearLayout(MainActivity.this);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = tv(c.name, Theme.FS_TITLE, Theme.txt(MainActivity.this), Theme.medium());
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            nameRow.addView(name, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (c.group) {
                TextView tag = tv("群", Theme.FS_LABEL, Theme.accent(MainActivity.this), Theme.medium());
                tag.setBackground(Theme.round(Theme.accentBg(MainActivity.this), dp(6)));
                tag.setPadding(dp(6), dp(1), dp(6), dp(1));
                nameRow.addView(tag);
            }
            mid.addView(nameRow);
            String pvText;
            int pvColor;
            if (hit != null) {
                pvText = (hit.sender != null && !hit.sender.isEmpty() && !"我".equals(hit.sender)
                        ? hit.sender + "：" : "") + hitSnippet(hit.text == null ? "" : hit.text, qNow);
                pvColor = Theme.txt(MainActivity.this);
            } else {
                pvText = c.preview == null ? "" : c.preview;
                pvColor = Theme.faint(MainActivity.this);
            }
            TextView pv = tv(pvText, Theme.FS_SMALL, pvColor, hit != null ? Theme.medium() : null);
            pv.setSingleLine(true);
            pv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams pvp = new LinearLayout.LayoutParams(-1, -2);
            pvp.topMargin = dp(3);
            mid.addView(pv, pvp);
            row.addView(mid, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            // 右侧：时间 + 条数（搜索命中时换成匹配条数）
            LinearLayout right = new LinearLayout(MainActivity.this);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setGravity(Gravity.END);
            TextView time = tv(fmtListTime(hit != null ? hit.ts : c.maxT), Theme.FS_MICRO, Theme.faint(MainActivity.this), null);
            time.setSingleLine(true);
            time.setGravity(Gravity.END);
            right.addView(time, new LinearLayout.LayoutParams(-2, -2));
            TextView cnt = tv(hit != null ? hit.count + " 处" : fmtCount(c.count) + " 条",
                    Theme.FS_MICRO, hit != null ? Theme.accent(MainActivity.this) : Theme.faint(MainActivity.this),
                    hit != null ? Theme.medium() : Theme.mono());
            cnt.setSingleLine(true);
            cnt.setGravity(Gravity.END);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
            cp.topMargin = dp(3);
            right.addView(cnt, cp);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(64), -2);
            rlp.leftMargin = dp(8);
            row.addView(right, rlp);

            if (selMode) {
                TextView ck = new TextView(MainActivity.this);
                ck.setText(sel ? "✓" : "");
                ck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                ck.setTextColor(sel ? Theme.onAccent(MainActivity.this) : Theme.faint(MainActivity.this));
                ck.setGravity(Gravity.CENTER);
                ck.setBackground(sel ? Theme.circle(Theme.accent(MainActivity.this))
                        : Theme.roundStroked(Theme.card(MainActivity.this), Theme.lineOn(MainActivity.this, Theme.card(MainActivity.this)), dp(11), dp(1)));
                int ckSz = Theme.boxPx(MainActivity.this, 22);
                LinearLayout.LayoutParams ckp = new LinearLayout.LayoutParams(ckSz, ckSz);
                ckp.leftMargin = dp(10);
                row.addView(ck, ckp);
            }

            wrap.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }
    }

    // ============================================================
    // 页：聊天详情
    // ============================================================
    private View buildDetailPage() {
        final ChatMeta chat = detailChat;
        detailRows.clear();
        detailRows.addAll(loadMessages(chat, detailLimit));

        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);

        // 顶栏：返回 + 导出此会话（会话名已经在页头大标题里）
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(10), dp(0), dp(16), dp(6));

        TextView back = tv("‹ 返回", Theme.FS_BODY, Theme.accent(this), Theme.medium());
        back.setPadding(dp(8), dp(8), dp(8), dp(8));
        back.setOnClickListener(x -> { detailChat = null; showTab(0); });
        head.addView(back);

        View sp = new View(this);
        head.addView(sp, lp(0, 1, 1));

        TextView exp = tv("导出此会话", Theme.FS_BODY, Theme.accent(this), Theme.medium());
        exp.setPadding(dp(10), dp(8), dp(4), dp(8));
        exp.setOnClickListener(x -> {
            selected.clear();
            selected.add(chat.id);
            selMode = false;
            detailChat = null;
            showTab(1);
        });
        head.addView(exp);
        v.addView(head);

        View line = new View(this);
        line.setBackgroundColor(Theme.lineOn(this, Theme.bg(this)));
        v.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));

        if (detailRows.isEmpty()) {
            LinearLayout box = card();
            LinearLayout.LayoutParams bp = gap(16, 16, 16, 0);
            box.setLayoutParams(bp);
            box.addView(tv("这个会话没有可显示的消息", Theme.FS_BODY, Theme.muted(this), null));
            v.addView(box);
            return v;
        }

        // 列表项：DAY 分隔 / MORE / MsgRow
        ArrayList<Object> items = new ArrayList<>();
        if (detailTruncated) items.add("MORE");
        String lastDay = null;
        SimpleDateFormat dayF = new SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA);
        for (MsgRow m : detailRows) {
            String d = m.ts > 0 ? dayF.format(new Date(m.ts * 1000L)) : "时间未知";
            if (!d.equals(lastDay)) { items.add("DAY:" + d); lastDay = d; }
            items.add(m);
        }

        ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setVerticalScrollBarEnabled(false);
        lv.setClipToPadding(false);
        lv.setPadding(dp(4), dp(6), dp(4), dp(12));
        lv.setAdapter(new MsgAdapter(items, chat));
        int jumpTo = items.size() - 1;
        if (detailJumpTs > 0) {
            for (int i = 0; i < items.size(); i++) {
                Object o = items.get(i);
                if (o instanceof MsgRow && ((MsgRow) o).ts == detailJumpTs) { jumpTo = i; break; }
            }
            detailJumpTs = 0;
        }
        lv.setSelection(jumpTo);
        lv.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < items.size() && "MORE".equals(items.get(pos))) {
                detailLimit = 0;
                showTab(0);
            }
        });
        v.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return v;
    }

    private final class MsgAdapter extends BaseAdapter {
        final ArrayList<Object> items;
        final ChatMeta chat;

        MsgAdapter(ArrayList<Object> items, ChatMeta chat) { this.items = items; this.chat = chat; }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            Object o = items.get(pos);
            if (o instanceof String) {
                String s = (String) o;
                if ("MORE".equals(s)) {
                    TextView t = tv("只显示最近 " + fmtCount(detailLimit) + " 条（共 " + fmtCount(detailTotal) + " 条）\n点此加载全部",
                            Theme.FS_SMALL, Theme.accent(MainActivity.this), Theme.medium());
                    t.setGravity(Gravity.CENTER);
                    t.setPadding(dp(16), dp(14), dp(16), dp(10));
                    t.setLineSpacing(dp(3), 1.1f);
                    return t;
                }
                String label = s.startsWith("DAY:") ? s.substring(4) : s;
                LinearLayout wrap = new LinearLayout(MainActivity.this);
                wrap.setGravity(Gravity.CENTER);
                wrap.setPadding(0, dp(8), 0, dp(4));
                TextView t = tv(label, Theme.FS_MICRO, Theme.faint(MainActivity.this), Theme.mono());
                t.setPadding(dp(10), dp(3), dp(10), dp(3));
                t.setBackground(Theme.round(Theme.inset(MainActivity.this), dp(10)));
                wrap.addView(t);
                return wrap;
            }

            final MsgRow m = (MsgRow) o;
            final boolean mine = "我".equals(m.sender);

            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(14), dp(3), dp(14), dp(3));
            wrap.setGravity(mine ? Gravity.END : Gravity.START);

            if (chat.group && !mine) {
                TextView sn = tv(m.sender, Theme.FS_MICRO, Theme.muted(MainActivity.this), Theme.medium());
                sn.setPadding(dp(4), 0, dp(4), dp(2));
                wrap.addView(sn, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            final TextView bubble = new TextView(MainActivity.this);
            bubble.setText(m.text == null ? "" : m.text);
            bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_STATE);
            bubble.setTextColor(Theme.txt(MainActivity.this));
            bubble.setLineSpacing(dp(3), 1.25f);
            bubble.setPadding(dp(13), dp(9), dp(13), dp(9));
            if (mine) {
                bubble.setBackground(Theme.roundStroked(Theme.accentBg(MainActivity.this),
                        Theme.withAlpha(Theme.accent(MainActivity.this), 0x66), dp(16), dp(1)));
            } else {
                bubble.setBackground(Theme.roundStroked(Theme.card(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)), dp(16), dp(1)));
            }
            bubble.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.76));
            bubble.setOnLongClickListener(v -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("TIM 消息", m.text == null ? "" : m.text));
                    toast("已复制这条消息");
                } catch (Throwable ignored) {}
                return true;
            });
            wrap.addView(bubble, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView tm = tv(fmtTime(m.ts), Theme.FS_MICRO, Theme.faint(MainActivity.this), Theme.mono());
            LinearLayout.LayoutParams tmp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tmp.topMargin = dp(2);
            tmp.leftMargin = dp(4);
            tmp.rightMargin = dp(4);
            wrap.addView(tm, tmp);
            return wrap;
        }
    }

    // ============================================================
    // 页：导出
    // ============================================================
    private View buildExportPage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(16), dp(4), dp(16), dp(26));
        sv.addView(v);

        // ---- 范围 ----
        v.addView(section("范围"));
        LinearLayout c1 = card();
        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout cl = new LinearLayout(this);
        cl.setOrientation(LinearLayout.VERTICAL);
        String scope = selected.isEmpty() ? "全部会话" : "已选 " + selected.size() + " 个会话";
        cl.addView(tv(scope, Theme.FS_DISPLAY, Theme.txt(this), Theme.medium()));
        String info = selected.isEmpty()
                ? "共 " + chats.size() + " 个会话、" + fmtCount(totalMsgs()) + " 条消息"
                : "已选 " + fmtCount(selectedMsgs()) + " 条 / 共 " + fmtCount(totalMsgs()) + " 条";
        TextView infoTv = tv(info, Theme.FS_BODY, Theme.muted(this), null);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(-1, -2);
        ip.topMargin = dp(3);
        cl.addView(infoTv, ip);
        r1.addView(cl, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView pick = tv(selected.isEmpty() ? "选择会话 ›" : "重选 ›", Theme.FS_BODY, Theme.accent(this), Theme.medium());
        pick.setPadding(dp(10), dp(8), dp(4), dp(8));
        pick.setOnClickListener(x -> {
            selMode = true;
            detailChat = null;
            showTab(0);
        });
        r1.addView(pick);
        c1.addView(r1);
        if (!selected.isEmpty()) {
            TextView clr = tv("清除选择，改为导出全部", Theme.FS_SMALL, Theme.faint(this), null);
            clr.setPadding(0, dp(10), 0, dp(2));
            clr.setOnClickListener(x -> { selected.clear(); showTab(1); });
            c1.addView(clr);
        }
        v.addView(c1);

        // ---- 格式 ----
        v.addView(section("格式 · 可多选"));
        LinearLayout c2 = card();
        FlowLayout fl = new FlowLayout(this);
        fl.setGaps(dp(8), dp(8));
        String[][] fmts = {{"txt", "TXT 文本"}, {"md", "Markdown"}, {"html", "HTML 网页"},
                {"json", "JSON"}, {"jsonl", "JSONL"}, {"csv", "CSV 表格"}};
        for (String[] f : fmts) {
            fl.addView(chip(f[1], fmtSel.contains(f[0]), () -> {
                if (fmtSel.contains(f[0])) fmtSel.remove(f[0]); else fmtSel.add(f[0]);
                savePrefs();
                showTab(1);
            }));
        }
        c2.addView(fl);
        TextView fmtHint = tv("HTML 可直接用浏览器打开；TXT 会在 chats/ 里按会话各出一份", Theme.FS_MICRO, Theme.faint(this), null);
        LinearLayout.LayoutParams fhp = new LinearLayout.LayoutParams(-1, -2);
        fhp.topMargin = dp(10);
        c2.addView(fmtHint, fhp);
        v.addView(c2);

        // ---- 时间 ----
        v.addView(section("时间范围"));
        LinearLayout c3 = card();
        FlowLayout fl2 = new FlowLayout(this);
        fl2.setGaps(dp(8), dp(8));
        String[][] ranges = {{"all", "全部"}, {"7d", "近 7 天"}, {"30d", "近 30 天"}, {"year", "今年"}};
        for (String[] r : ranges) {
            fl2.addView(chip(r[1], rangeSel.equals(r[0]), () -> { rangeSel = r[0]; savePrefs(); showTab(1); }));
        }
        c3.addView(fl2);
        v.addView(c3);

        // ---- 内容 ----
        v.addView(section("内容"));
        LinearLayout c4 = card();
        FlowLayout fl3 = new FlowLayout(this);
        fl3.setGaps(dp(8), dp(8));
        String[][] types = {{"all", "全部内容"}, {"text", "仅文字"}, {"media", "仅图片 / 视频 / 语音"}, {"file", "仅文件"}};
        for (String[] t : types) {
            fl3.addView(chip(t[1], typeSel.equals(t[0]), () -> { typeSel = t[0]; savePrefs(); showTab(1); }));
        }
        c4.addView(fl3);
        v.addView(c4);

        // ---- 打包 ----
        v.addView(section("其他"));
        LinearLayout c5 = card();
        LinearLayout zr = new LinearLayout(this);
        zr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout zc = new LinearLayout(this);
        zc.setOrientation(LinearLayout.VERTICAL);
        zc.addView(tv("打包为 ZIP", Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
        zc.addView(tv("把生成的文件打进一个压缩包，只留一个文件", Theme.FS_SMALL, Theme.faint(this), null));
        zr.addView(zc, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(zipSel);
        sw.setThumbTintList(android.content.res.ColorStateList.valueOf(zipSel ? Theme.accent(this) : Theme.faint(this)));
        sw.setOnCheckedChangeListener((btn, checked) -> { zipSel = checked; savePrefs(); showTab(1); });
        zr.addView(sw);
        c5.addView(zr);
        v.addView(c5);

        // ---- 主操作 ----
        Button go = actionButton("开始导出" + (selected.isEmpty() ? " · 全部会话" : " · " + selected.size() + " 个会话"), 0);
        go.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_STATE);
        go.setGravity(Gravity.CENTER);
        go.setSingleLine(false);
        go.setMinimumHeight(dp(54));
        go.setPadding(dp(16), dp(14), dp(16), dp(14));
        go.setBackgroundTintList(null);
        go.setBackground(Theme.ripple(Theme.accent(this), 0, dp(18), 0));
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-1, -2);
        gp.topMargin = dp(18);
        go.setOnClickListener(x -> doExport());
        v.addView(go, gp);

        // 状态 / 上次结果
        exportStatus = tv("", Theme.FS_BODY, Theme.muted(this), null);
        exportStatus.setLineSpacing(dp(2), 1.15f);
        LinearLayout.LayoutParams esp = new LinearLayout.LayoutParams(-1, -2);
        esp.topMargin = dp(12);
        exportStatus.setLayoutParams(esp);
        if (exportStartedAt > 0) {
            exportStatus.setText("TIM 正在导出，完成后会回到这里显示结果。");
            exportStatus.setTextColor(Theme.muted(this));
        } else if (lastResult != null && !lastResult.isEmpty()) {
            exportStatus.setText((lastResultOk ? "✓ 上次导出：" : "✕ 上次导出失败：") + lastResult
                    + (lastResultAt > 0 ? "\n" + fmtFull(lastResultAt) : ""));
            exportStatus.setTextColor(lastResultOk ? Theme.green(this) : Theme.pink(this));
        } else {
            exportStatus.setVisibility(View.GONE);
        }
        v.addView(exportStatus);

        return sv;
    }

    private void doExport() {
        if (fmtSel.isEmpty()) {
            toast("至少选一种格式");
            return;
        }
        if (zipSel && fmtSel.size() == 0) {
            toast("至少选一种格式");
            return;
        }
        ExportConfig cfg = new ExportConfig();
        if (!selected.isEmpty()) cfg.chatIds = new HashSet<>(selected);
        long now = System.currentTimeMillis() / 1000L;
        if ("7d".equals(rangeSel)) cfg.from = now - 7L * 86400;
        else if ("30d".equals(rangeSel)) cfg.from = now - 30L * 86400;
        else if ("year".equals(rangeSel)) {
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.DAY_OF_YEAR, 1);
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            cfg.from = cal.getTimeInMillis() / 1000L;
        }
        cfg.types = typeSel;
        cfg.formats.clear();
        cfg.formats.addAll(fmtSel);
        cfg.zip = zipSel;

        // 先把 TIM 拉回前台（ColorOS 会冻结后台进程，导出必须在前台跑），再发导出指令
        final Intent i = new Intent(ACTION_EXPORT);
        i.setPackage(TIM_PKG);
        i.putExtra("cfg", cfg.toJson());
        exportStartedAt = System.currentTimeMillis();
        if (exportStatus != null) {
            exportStatus.setVisibility(View.VISIBLE);
            exportStatus.setTextColor(Theme.muted(this));
            exportStatus.setText("TIM 正在导出，完成后会回到这里显示结果。");
        }
        boolean brought = false;
        try {
            Intent li = new Intent();
            li.setComponent(new ComponentName(TIM_PKG, TIM_ACT));
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT);
            startActivity(li);
            brought = true;
            toast("正在导出，TIM 里会显示进度");
        } catch (Throwable ignored) {}
        if (brought) {
            mainH.postDelayed(() -> {
                try { sendBroadcast(i); } catch (Throwable ignored) {}
            }, 600);
        } else {
            sendBroadcast(i);
            toast("已通知 TIM 开始导出");
        }
    }

    // ============================================================
    // 页：关于
    // ============================================================
    private View buildAboutPage() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(16), dp(4), dp(16), dp(26));
        sv.addView(v);

        String ver = "1.1.0";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Throwable ignored) {}

        // 版本卡
        v.addView(section("版本"));
        LinearLayout c1 = card();
        LinearLayout vr = new LinearLayout(this);
        vr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout vt = new LinearLayout(this);
        vt.setOrientation(LinearLayout.VERTICAL);
        vt.addView(tv("TIM 聊天记录导出", Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
        vt.addView(tv("v" + ver + " · LSPosed 模块 · com.tencent.tim", Theme.FS_SMALL, Theme.faint(this), Theme.mono()));
        vr.addView(vt, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c1.addView(vr);
        TextView d = body("把 TIM 本地数据库里的聊天记录解密并导出。全程在 TIM 进程内、本机完成：不联网、不上传、只读数据库。支持应用内直接浏览、选择性导出、多种格式与 ZIP 打包。", Theme.muted(this));
        d.setLineSpacing(dp(3), 1.2f);
        LinearLayout.LayoutParams dp1 = new LinearLayout.LayoutParams(-1, -2);
        dp1.topMargin = dp(10);
        c1.addView(d, dp1);
        v.addView(c1);

        // 外观
        v.addView(section("外观"));
        LinearLayout c2 = card();
        LinearLayout sr = new LinearLayout(this);
        sr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout st = new LinearLayout(this);
        st.setOrientation(LinearLayout.VERTICAL);
        st.addView(tv("主题", Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
        st.addView(tv("跟随系统，或固定一种", Theme.FS_SMALL, Theme.faint(this), null));
        sr.addView(st, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c2.addView(sr);
        FlowLayout tf = new FlowLayout(this);
        tf.setGaps(dp(8), dp(8));
        String[][] modes = {{"0", "跟随系统"}, {"1", "浅色"}, {"2", "深色"}};
        for (String[] m : modes) {
            final int mv = Integer.parseInt(m[0]);
            tf.addView(chip(m[1], themeMode == mv, () -> {
                themeMode = mv;
                Theme.mode = mv;
                savePrefs();
                showTab(2);
            }));
        }
        LinearLayout.LayoutParams tfp = new LinearLayout.LayoutParams(-1, -2);
        tfp.topMargin = dp(12);
        c2.addView(tf, tfp);
        v.addView(c2);

        // TIM 内入口
        v.addView(section("TIM 内的入口"));
        LinearLayout c3 = card();
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout rt = new LinearLayout(this);
        rt.setOrientation(LinearLayout.VERTICAL);
        rt.addView(tv("悬浮按钮「导出」", Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
        rt.addView(tv("在 TIM 主界面右侧显示，点了直接打开这里", Theme.FS_SMALL, Theme.faint(this), null));
        r.addView(rt, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(entryVisible);
        sw.setThumbTintList(android.content.res.ColorStateList.valueOf(entryVisible ? Theme.accent(this) : Theme.faint(this)));
        sw.setOnCheckedChangeListener((btn, checked) -> {
            entryVisible = checked;
            savePrefs();
            Intent i = new Intent(ACTION_ENTRY);
            i.setPackage(TIM_PKG);
            i.putExtra("visible", checked);
            sendBroadcast(i);
            toast(checked ? "已开启（回到 TIM 时生效）" : "已隐藏（回到 TIM 时生效）");
        });
        r.addView(sw);
        c3.addView(r);
        TextView hint2 = tv("TIM 没在运行时，改动会在下次打开 TIM 时生效。", Theme.FS_MICRO, Theme.faint(this), null);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, -2);
        hp.topMargin = dp(8);
        c3.addView(hint2, hp);
        v.addView(c3);

        // 导出位置
        v.addView(section("导出位置"));
        LinearLayout c4 = card();
        c4.addView(tv("内部存储 / Download / TIMChatExport/", Theme.FS_BODY, Theme.txt(this), Theme.mono()));
        TextView p = body("· 按所选格式生成 TIMChatExport.html / .md / .txt / .json / .jsonl / .csv\n· 勾选 TXT 时 chats/ 每个会话一份\n· 勾选打包时生成 TIMChatExport-时间.zip\n· 下次导出会先清掉上次的文件", Theme.muted(this));
        p.setLineSpacing(dp(3), 1.2f);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, -2);
        pp.topMargin = dp(8);
        c4.addView(p, pp);
        v.addView(c4);

        // 更多项目
        v.addView(section("更多项目 · wlmosv-png"));
        LinearLayout c5 = card();
        c5.setPadding(dp(16), dp(4), dp(16), dp(4));
        String[][] projects = {
                {"WPAForge", "WPA / WPA2 密码审计与破解（需 Root）· 观测 / 审计 / 破解 / WPS / 局域网侦察",
                        "https://github.com/wlmosv-png/wpaforge"},
                {"TGAutoSign", "Telegram 每日自动签到 · Xposed 模块 · libxposed API 102",
                        "https://github.com/wlmosv-png/TGAutoSign"},
                {"ScreenBox", "Android 截图整理：本地 OCR 搜索、按内容归档",
                        "https://github.com/wlmosv-png/ScreenBox"},
                {"apk-index", "本地 APK / AAR / DEX 结构索引 + MCP Server · 17 个工具",
                        "https://github.com/wlmosv-png/apk-index"},
                {"GitHub 主页", "wlmosv-png · 全部开源项目", "https://github.com/wlmosv-png"},
        };
        for (int i = 0; i < projects.length; i++) {
            final String url = projects[i][2];
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(2), dp(12), dp(2), dp(12));
            row.setBackground(Theme.ripple(Theme.card(this), 0, dp(10), 0));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.addView(tv(projects[i][0], Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
            TextView desc = tv(projects[i][1], Theme.FS_SMALL, Theme.faint(this), null);
            desc.setLineSpacing(dp(2), 1.15f);
            LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(-1, -2);
            dp2.topMargin = dp(2);
            col.addView(desc, dp2);
            row.addView(col, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView arrow = tv("↗", Theme.FS_TITLE, Theme.accent(this), null);
            LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-2, -2);
            ap.leftMargin = dp(8);
            row.addView(arrow, ap);
            row.setOnClickListener(x -> openUrl(url));
            c5.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (i < projects.length - 1) {
                View div = new View(this);
                div.setBackgroundColor(Theme.lineOn(this, Theme.card(this)));
                c5.addView(div, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
            }
        }
        v.addView(c5);

        // 操作
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(20);
        v.addView(btns, blp);

        Button refresh = actionButton("同步聊天列表", 1);
        refresh.setOnClickListener(x -> {
            syncFromTim();
            showTab(2);
        });
        btns.addView(refresh, lp(0, Theme.boxPx(this, 46), 1));

        Button clear = actionButton("清空本地缓存", 2);
        clear.setOnClickListener(x -> {
            File vd = ViewSinkProvider.viewDir(this);
            File[] fs = vd.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            loadChats();
            toast("已清空应用内缓存");
            showTab(2);
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, Theme.boxPx(this, 46));
        clp.weight = 1;
        clp.leftMargin = dp(10);
        btns.addView(clear, clp);

        return sv;
    }

    // ============================================================
    // 时间 / 数字格式
    // ============================================================
    private static String fmtCount(long n) {
        if (n >= 100000000L) return String.format(Locale.US, "%.2f亿", n / 100000000.0);
        if (n >= 10000L) return String.format(Locale.US, "%.1f万", n / 10000.0);
        return String.valueOf(n);
    }

    private static String fmtListTime(long sec) {
        if (sec <= 0) return "";
        Date d = new Date(sec * 1000L);
        Calendar now = Calendar.getInstance();
        Calendar t = Calendar.getInstance();
        t.setTime(d);
        boolean sameYear = now.get(Calendar.YEAR) == t.get(Calendar.YEAR);
        boolean today = sameYear && now.get(Calendar.DAY_OF_YEAR) == t.get(Calendar.DAY_OF_YEAR);
        if (today) return new SimpleDateFormat("HH:mm", Locale.CHINA).format(d);
        if (sameYear) return new SimpleDateFormat("MM-dd", Locale.CHINA).format(d);
        return new SimpleDateFormat("yy-MM-dd", Locale.CHINA).format(d);
    }

    private static String fmtTime(long sec) {
        if (sec <= 0) return "";
        return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(sec * 1000L));
    }

    private static String fmtFull(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(ms));
    }
}
