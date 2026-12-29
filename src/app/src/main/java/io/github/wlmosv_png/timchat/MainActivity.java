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
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.ContentUris;
import android.content.DialogInterface;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.provider.MediaStore;
import android.util.Log;
import android.view.WindowInsets;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.CompoundButton;
import android.widget.DatePicker;
import android.widget.ListAdapter;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.Iterator;
import org.json.JSONObject;
import android.content.res.ColorStateList;

import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.UnderlineSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.util.AttributeSet;
import android.widget.AbsListView;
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
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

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
import java.util.List;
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

    /** 导出的一条媒体（media.tsv 的一行） */
    static final class MediaRow {
        long ts;
        String chatName, chatId, sender, kind, rel, name;
        boolean missing, mine;
        long size, dur;
        int w, h;
    }

    // ---------- 状态 ----------
    private FrameLayout root;
    private LinearLayout pageHost;
    private final TextView[] tabViews = new TextView[4];
    private final View[] tabDots = new View[4];
    private final LinearLayout[] navCells = new LinearLayout[4];
    private final View[] navIcons = new View[4];
    private final TextView[] navLabels = new TextView[4];
    private final View[] navPills = new View[4];
    private LinearLayout navBar;
    private View navBarDiv;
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

    // ---- 导出内容（媒体）页 ----
    private final ArrayList<MediaRow> mediaAll = new ArrayList<>();
    private final ArrayList<MediaRow> mediaShown = new ArrayList<>();
    private String mediaFilter = "all";     // all | image | video | voice | file | missing
    private boolean mediaLoaded = false;
    private MediaRow pendingMedia;
    private static final int REQ_MEDIA_PERM = 9001;
    private long mediaMtime = -1;

    private final LinkedHashSet<String> fmtSel = new LinkedHashSet<>();
    private String rangeSel = "all";
    private String typeSel = "all";
    private boolean zipSel = false;
    private boolean incrSel = false;
    private boolean mediaSel = false;
    private boolean onlineSel = true;   // 在线补图：本地缺的图片按 md5 从 QQ 图床补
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

    /** 卡片：卡底 + 极淡描边 + 20dp 圆角（M3 surfaceContainer）。 */
    private LinearLayout card() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(Theme.roundStroked(Theme.card(this), Theme.edgeOn(this, Theme.card(this)),
                dp(20), dp(1)));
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
        col.addView(buildBottomNav());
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
                // 导出完成后把「选择会话」状态清掉：回到会话页时不该还停留在选中高亮
                selected.clear();
                selMode = false;
                if (ok) { mediaLoaded = false; mediaMtime = -1; }
                if (tab == 1) showTab(1);
                else if (tab == 2) showTab(2);
                if (ok) onDataReady();
            }
        };
        IntentFilter df = new IntentFilter(ACTION_DONE);
        try { registerReceiver(doneReceiver, df, Context.RECEIVER_EXPORTED); }
        catch (Throwable t) { registerReceiver(doneReceiver, df); }

        int startTab = 0;
        try { startTab = prefs.getInt("tab", 0); } catch (Throwable ignored) {}
        if (startTab < 0 || startTab > 3) startTab = 0;
        showTab(startTab);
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
        if (closeReader()) return;
        if (selMode) {
            selMode = false;
            showTab(0);
            return;
        }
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
            boolean dark = Theme.dark(this);
            w.setStatusBarColor(bg);
            w.setNavigationBarColor(bg);
            if (Build.VERSION.SDK_INT >= 29) {
                // 不让系统给导航栏叠半透明对比遮罩（亮色模式下会变灰/变黑）
                try { w.setNavigationBarContrastEnforced(false); } catch (Throwable ignored) {}
                try { w.setStatusBarContrastEnforced(false); } catch (Throwable ignored) {}
            }
            View dv = w.getDecorView();
            int flags = dv.getSystemUiVisibility();
            int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) light |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            if (dark) flags &= ~light;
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
        incrSel = prefs.getBoolean("incremental", false);
        mediaSel = prefs.getBoolean("media", false);
        onlineSel = prefs.getBoolean("onlineMedia", true);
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
                .putBoolean("incremental", incrSel)
                .putBoolean("media", mediaSel)
                .putBoolean("onlineMedia", onlineSel)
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

    // ============================================================
    // 导出内容（媒体）数据
    // ============================================================

    /** 读 media.tsv（导出时由 TIM 进程写入） */
    private void loadMedia() {
        mediaAll.clear();
        File f = new File(ViewSinkProvider.viewDir(this), "media.tsv");
        if (!f.exists()) { mediaLoaded = true; mediaMtime = -1; return; }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", -1);
                if (p.length < 13) continue;
                MediaRow m = new MediaRow();
                m.ts = parseLong(p[0]);
                m.chatName = tsvUn(p[1]);
                m.chatId = p[2];
                m.sender = tsvUn(p[3]);
                m.kind = p[4];
                m.rel = tsvUn(p[5]);
                m.missing = "1".equals(p[6]);
                m.size = parseLong(p[7]);
                m.dur = parseLong(p[8]);
                m.w = (int) parseLong(p[9]);
                m.h = (int) parseLong(p[10]);
                m.name = tsvUn(p[11]);
                m.mine = "1".equals(p[12]);
                mediaAll.add(m);
            }
        } catch (Throwable ignored) {}
        mediaLoaded = true;
        mediaMtime = f.lastModified();
    }

    /** 导出结果摘要（export_info.tsv） */
    private HashMap<String, String> readExportInfo() {
        HashMap<String, String> map = new HashMap<>();
        File f = new File(ViewSinkProvider.viewDir(this), "export_info.tsv");
        if (!f.exists()) return map;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                int i = line.indexOf('=');
                if (i > 0) map.put(line.substring(0, i), line.substring(i + 1));
            }
        } catch (Throwable ignored) {}
        return map;
    }

    private String exportInfoSubtitle() {
        HashMap<String, String> info = readExportInfo();
        if (info.isEmpty()) return "还没有导出过内容";
        String t = info.get("time");
        if (t == null) t = "";
        return (t.isEmpty() ? "" : t + " · ")
                + info.getOrDefault("chats", "0") + " 个会话 · "
                + fmtCount(parseLong(info.getOrDefault("msgs", "0"))) + " 条";
    }

    /** 过滤媒体列表 */
    private void applyMediaFilter() {
        mediaShown.clear();
        for (MediaRow m : mediaAll) {
            if ("missing".equals(mediaFilter)) { if (m.missing) mediaShown.add(m); }
            else if ("all".equals(mediaFilter) || mediaFilter.equals(m.kind)) mediaShown.add(m);
        }
        java.util.Collections.sort(mediaShown, (a, b) -> Long.compare(b.ts, a.ts));
    }

    private int mediaCount(String kind) {
        int n = 0;
        for (MediaRow m : mediaAll) {
            if ("missing".equals(kind)) { if (m.missing) n++; }
            else if (kind.equals(m.kind)) n++;
        }
        return n;
    }

    /** 导出目录里的媒体文件 */
    private File mediaFile(MediaRow m) {
        if (m == null || m.rel == null || m.rel.isEmpty()) return null;
        return new File("/storage/emulated/0/Download/TIMChatExport", m.rel);
    }

    private static String fmtSize(long n) {
        if (n <= 0) return "";
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.0f KB", n / 1024.0);
        return String.format(Locale.US, "%.1f MB", n / 1024.0 / 1024.0);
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
    // 底部导航（M3 NavigationBar 风格：图标 + 标签，选中态胶囊）
    // ============================================================
    private View buildBottomNav() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        View div = new View(this);
        div.setBackgroundColor(Theme.edgeOn(this, Theme.bg(this)));
        wrap.addView(div, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        navBarDiv = div;
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(6), dp(6), dp(6));
        bar.setBackgroundColor(Theme.bg(this));
        navBar = bar;
        String[] names = {"会话", "导出", "文件", "关于"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, dp(6), 0, dp(6));

            FrameLayout pillWrap = new FrameLayout(this);
            View pill = new View(this);
            pill.setBackground(Theme.round(Theme.accentBg(this), dp(16)));
            FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(dp(56), dp(30));
            plp.gravity = Gravity.CENTER_HORIZONTAL;
            pillWrap.addView(pill, plp);
            View ic = navIcon(i, false);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(22), dp(22));
            ilp.gravity = Gravity.CENTER;
            pillWrap.addView(ic, ilp);
            cell.addView(pillWrap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView lb = tv(names[i], 10.5f, Theme.faint(this), Theme.medium());
            lb.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lbp.topMargin = dp(3);
            cell.addView(lb, lbp);

            cell.setOnClickListener(v -> { if (idx != tab || detailChat != null) showTab(idx); });
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            bar.addView(cell, cp);
            navCells[i] = cell;
            navIcons[i] = ic;
            navLabels[i] = lb;
            navPills[i] = pill;
        }
        wrap.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    /** 用 Canvas 画的极简线性图标（不依赖字体符号，跨 ROM 一致）。 */
    private View navIcon(final int idx, final boolean on) {
        final int color = on ? Theme.accent(this) : Theme.faint(this);
        final float d = getResources().getDisplayMetrics().density;
        return new View(this) {
            final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                pen.setColor(Theme.dark(MainActivity.this) ? color : color);
                pen.setStyle(Paint.Style.STROKE);
                pen.setStrokeCap(Paint.Cap.ROUND);
                pen.setStrokeJoin(Paint.Join.ROUND);
                pen.setStrokeWidth(1.9f * d);
                float w = getWidth(), h = getHeight();
                float cx = w / 2f, cy = h / 2f;
                float r = w * 0.34f;
                switch (idx) {
                    case 0: // 对话气泡
                        c.drawRoundRect(new RectF(cx - r, cy - r * 0.88f, cx + r, cy + r * 0.55f),
                                r * 0.75f, r * 0.75f, pen);
                        c.drawLine(cx - r * 0.45f, cy + r * 0.5f, cx - r * 0.62f, cy + r * 0.95f, pen);
                        c.drawLine(cx - r * 0.62f, cy + r * 0.95f, cx - r * 0.05f, cy + r * 0.55f, pen);
                        break;
                    case 1: // 下载箭头 + 底线
                        c.drawLine(cx, cy - r, cx, cy + r * 0.35f, pen);
                        c.drawLine(cx - r * 0.5f, cy - r * 0.15f, cx, cy + r * 0.35f, pen);
                        c.drawLine(cx + r * 0.5f, cy - r * 0.15f, cx, cy + r * 0.35f, pen);
                        c.drawLine(cx - r * 0.85f, cy + r * 0.95f, cx + r * 0.85f, cy + r * 0.95f, pen);
                        break;
                    case 2: // 文档
                        c.drawRoundRect(new RectF(cx - r * 0.72f, cy - r, cx + r * 0.72f, cy + r),
                                r * 0.35f, r * 0.35f, pen);
                        for (int k = 0; k < 3; k++) {
                            float yy = cy - r * 0.42f + k * r * 0.45f;
                            c.drawLine(cx - r * 0.38f, yy, cx + (k == 2 ? -r * 0.05f : r * 0.38f), yy, pen);
                        }
                        break;
                    default: // 信息圆点
                        c.drawCircle(cx, cy, r, pen);
                        c.drawCircle(cx, cy - r * 0.42f, 1.4f * d, solid(color));
                        c.drawLine(cx, cy - r * 0.12f, cx, cy + r * 0.45f, pen);
                        break;
                }
            }
        };
    }

    private Paint solid(int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
        return p;
    }

    private void updateNav() {
        if (navBar != null) navBar.setBackgroundColor(Theme.bg(this));
        if (navBarDiv != null) navBarDiv.setBackgroundColor(Theme.edgeOn(this, Theme.bg(this)));
        for (int i = 0; i < 4; i++) {
            if (navPills[i] == null) continue;
            boolean on = (i == tab) && !(i == 0 && detailChat != null);
            navPills[i].setVisibility(on ? View.VISIBLE : View.INVISIBLE);
            navPills[i].setBackground(Theme.round(Theme.accentBg(this), dp(16)));
            navLabels[i].setTextColor(on ? Theme.accent(this) : Theme.faint(this));
            navLabels[i].setTypeface(on ? Theme.medium() : Typeface.DEFAULT);
            View old = navIcons[i];
            if (old != null && old.getParent() instanceof FrameLayout) {
                FrameLayout pw = (FrameLayout) old.getParent();
                pw.removeView(old);
                View ni = navIcon(i, on);
                FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(22), dp(22));
                ilp.gravity = Gravity.CENTER;
                pw.addView(ni, ilp);
                navIcons[i] = ni;
            }
        }
    }

    // ============================================================
    // 页面骨架：标题 + 内容
    // ============================================================
    private void showTab(int t) {
        tab = t;
        try { prefs.edit().putInt("tab", t).apply(); } catch (Throwable ignored) {}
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

        // 顶部：标题 / 副标题
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(20), dp(14), dp(20), dp(4));

        String title, sub;
        if (t == 0 && detailChat != null) {
            title = detailChat.name;
            sub = (detailChat.group ? "群聊" : "私聊") + " · " + fmtCount(detailChat.count) + " 条消息";
        } else if (t == 0) {
            if (selMode) {
                title = "选择会话";
            } else {
                title = "会话";
            }
            sub = chats.isEmpty() ? "还没有数据" : chats.size() + " 个会话 · " + fmtCount(totalMsgs()) + " 条消息";
            if (selMode) sub = "点会话勾选 · 选好后点右上角「完成」";
        } else if (t == 1) {
            title = "导出";
            sub = "选好范围与格式，导出到 Download/TIMChatExport/";
        } else if (t == 2) {
            title = "导出文件";
            sub = exportInfoSubtitle();
        } else {
            title = "关于";
            sub = "TIM 聊天记录导出 · LSPosed 模块";
        }
        TextView tt = tv(title, Theme.FS_HERO + 2, Theme.txt(this), Theme.bold());
        head.addView(tt);
        TextView st = tv(sub, Theme.FS_BODY, Theme.faint(this), null);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(-1, -2);
        stp.topMargin = dp(3);
        head.addView(st, stp);
        if (t == 0 && detailChat == null) headSub = st;

        // 选择会话模式：页头给 取消 / 完成
        if (t == 0 && selMode) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
            bp.topMargin = dp(10);
            TextView cancel = tv("‹ 取消", Theme.FS_ACTION, Theme.muted(this), Theme.medium());
            cancel.setPadding(dp(2), dp(8), dp(12), dp(8));
            cancel.setOnClickListener(v -> {
                selMode = false;
                showTab(0);
            });
            bar.addView(cancel);
            bar.addView(new View(this), lp(0, 1, 1));
            TextView cntTv = tv("已选 " + selected.size() + " 个", Theme.FS_BODY, Theme.muted(this), null);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
            cp.rightMargin = dp(8);
            bar.addView(cntTv, cp);
            TextView done = tv("完成", Theme.FS_ACTION, Theme.onAccent(this), Theme.medium());
            done.setPadding(dp(16), dp(8), dp(16), dp(8));
            done.setBackground(Theme.ripple(Theme.accent(this), 0, dp(18), 0));
            done.setOnClickListener(v -> {
                selMode = false;
                showTab(1);
            });
            bar.addView(done);
            head.addView(bar, bp);
        }

        pageHost.addView(head);

        View page;
        if (t == 0) page = detailChat != null ? buildDetailPage() : buildChatsPage();
        else if (t == 1) page = buildExportPage();
        else if (t == 2) page = buildExportFilesPage();
        else page = buildAboutPage();
        pageHost.addView(page, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        updateNav();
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
        et.setBackground(Theme.roundStroked(Theme.high(this), Theme.edgeOn(this, Theme.high(this)),
                dp(24), dp(1)));
        et.setPadding(dp(18), dp(12), dp(18), dp(12));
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
            bar.setPadding(dp(20), dp(2), dp(20), dp(2));
            bar.addView(new View(this), lp(0, 1, 1));
            TextView all = chip("全选", false, () -> { for (ChatMeta c : shown) selected.add(c.id); showTab(0); });
            bar.addView(all);
            TextView clr = chip("清空", false, () -> { selected.clear(); showTab(0); });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
            clp.leftMargin = dp(6);
            bar.addView(clr, clp);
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
            syncBtn.setBackground(Theme.ripple(Theme.high(this), 0, dp(18), 0));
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
        // 只有「会话」页才用 ChatAdapter 刷新；其它页（文件页）不能把 adapter 换成会话列表
        if (tab != 0 || detailChat != null) return;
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
                row.setBackground(Theme.ripple(Theme.accentBg(MainActivity.this),
                        Theme.withAlpha(Theme.accent(MainActivity.this), 0xCC), dp(18), dp(1.5f)));
            } else {
                row.setBackground(Theme.ripple(Theme.card(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)), dp(18), dp(1)));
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
    // 页：导出文件（原本导出的 HTML / TXT 等文本产物，模块内直接打开）
    // ============================================================
    static final class ExpFile {
        String kind;
        String name;      // view/exp/ 下的扁平文件名
        String label;     // 展示名（去编号前缀）
        long size;
        ArrayList<String> hits;   // 内容搜索命中行（null = 无命中/未搜索）
    }

    private final ArrayList<ExpFile> expFiles = new ArrayList<>();
    private long expMtime = -1;

    /** 清空应用内缓存（chats.tsv / chat_*.tsv / media.tsv / export_info.tsv / exp/ …）。 */
    private void clearViewCache() {
        File vd = ViewSinkProvider.viewDir(this);
        deleteTree(vd);
        expFiles.clear();
        expMtime = -1;
        mediaLoaded = false;
        mediaMtime = -1;
        mediaAll.clear();
        mediaShown.clear();
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteTree(c);
        } else {
            f.delete();
        }
    }

    private File expDir() {
        File d = new File(getFilesDir(), "view/exp");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void copyFile(File from, File to) throws java.io.IOException {
        File p = to.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (java.io.InputStream in = new FileInputStream(from);
             java.io.OutputStream out = new java.io.FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }


    /** 读 exp/exp_files.tsv 索引（导出时由 TIM 进程写入）。 */
    private void loadExpFiles() {
        expFiles.clear();
        File idx = new File(expDir(), "exp_files.tsv");
        if (!idx.exists()) return;
        expMtime = idx.lastModified();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(idx), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t");
                if (p.length < 3) continue;
                // 会话子页（chats_01_xxx.html）只是网页里的链接目标，不单独列在文件页
                if (p[1].startsWith("chats_") && p[1].endsWith(".html")) continue;
                File f = new File(expDir(), p[1]);
                if (!f.exists()) continue;
                ExpFile e = new ExpFile();
                e.kind = p[0];
                e.name = p[1];
                e.size = parseLong(p[2]);
                e.label = stripSeq(e.name);
                expFiles.add(e);
            }
        } catch (Throwable ignored) {}
        // 排序：html 在前，其余按名字
        Collections.sort(expFiles, (a, b) -> {
            boolean ha = "html".equals(a.kind), hb = "html".equals(b.kind);
            if (ha != hb) return ha ? -1 : 1;
            return a.name.compareTo(b.name);
        });
    }

    /** 把 01_宝宝🐑.txt / chats_01_xxx.txt 里的编号前缀去掉，展示更清爽。 */
    /** "yyyy.MM.dd" → {yyyy, MM, dd}（空/无效 → 今天）。 */
    private static int[] parseYmd(String s) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        if (s != null && s.length() >= 10) {
            try {
                String[] p = s.split("\\.");
                if (p.length == 3) {
                    return new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])};
                }
            } catch (Throwable ignored) {}
        }
        return new int[]{c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1, c.get(java.util.Calendar.DAY_OF_MONTH)};
    }

    private static String stripSeq(String name) {
        String s = name;
        int i = s.lastIndexOf('.');
        String ext = i >= 0 ? s.substring(i) : "";
        String base = i >= 0 ? s.substring(0, i) : s;
        if (base.startsWith("chats_")) base = base.substring(6);
        if (base.startsWith("TIMChatExport_")) base = base.substring("TIMChatExport_".length());
        // 去掉开头的 “01_”
        int u = base.indexOf('_');
        if (u > 0 && u <= 2 && base.substring(0, u).matches("\\d+")) base = base.substring(u + 1);
        return base + ext;
    }

    private View buildExportFilesPage() {
        expFiles.clear();
        loadExpFiles();
        applyExpFilter();

        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);

        if (expFiles.isEmpty()) {
            ScrollView sv = new ScrollView(this);
            sv.setVerticalScrollBarEnabled(false);
            LinearLayout w = new LinearLayout(this);
            w.setOrientation(LinearLayout.VERTICAL);
            w.setPadding(dp(16), dp(8), dp(16), dp(24));
            LinearLayout box = card();
            box.addView(tv("还没有导出的文件", Theme.FS_TITLE, Theme.txt(this), Theme.medium()));
            TextView d = tv("去「导出」页导出一次，生成的 HTML 网页和 TXT 聊天记录会出现在这里，可以直接在模块内打开看。",
                    Theme.FS_BODY, Theme.muted(this), null);
            d.setLineSpacing(dp(3), 1.2f);
            LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(-1, -2);
            dp2.topMargin = dp(6);
            box.addView(d, dp2);
            TextView go = tv("去导出 ›", Theme.FS_BODY, Theme.accent(this), Theme.medium());
            go.setPadding(0, dp(12), 0, dp(2));
            go.setOnClickListener(x -> showTab(1));
            box.addView(go);
            w.addView(box, gap(0, 8, 0, 0));
            sv.addView(w);
            return sv;
        }

        // ---- 搜索框 ----
        EditText et = new EditText(this);
        et.setHint("搜索导出文件（文件名 / 内容）");
        et.setHintTextColor(Theme.faint(this));
        et.setTextColor(Theme.txt(this));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_BODY);
        et.setSingleLine(true);
        et.setBackground(Theme.roundStroked(Theme.high(this), Theme.edgeOn(this, Theme.high(this)),
                dp(24), dp(1)));
        et.setPadding(dp(18), dp(12), dp(18), dp(12));
        et.setText(expQuery);
        LinearLayout.LayoutParams elp = gap(14, 4, 14, 6);
        v.addView(et, elp);

        expStatus = tv("", Theme.FS_SMALL, Theme.muted(this), null);
        expStatus.setPadding(dp(20), 0, dp(20), dp(4));
        expStatus.setVisibility(View.GONE);
        v.addView(expStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                expQuery = s.toString();
                applyExpFilter();
                expStatus.setVisibility(View.GONE);
                refreshExpList();
                if (!expQuery.trim().isEmpty()) searchExpContent(expQuery.trim());
            }
        });

        ListView lv = new ListView(this);
        expListView = lv;
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setVerticalScrollBarEnabled(false);
        lv.setClipToPadding(false);
        lv.setPadding(dp(14), dp(4), dp(14), dp(20));
        lv.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return expShown.size(); }
            @Override public Object getItem(int i) { return expShown.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                ExpFile e = expShown.get(pos);
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(13), dp(14), dp(13));
                row.setBackground(Theme.ripple(Theme.card(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)),
                        dp(Theme.RADIUS_CARD), dp(1)));

                String kLabel = expKindLabel(e.kind);
                TextView ic = tv(kLabel, kLabel.length() >= 4 ? 9.5f : 11.5f,
                        expKindColor(e.kind), Theme.medium());
                ic.setGravity(Gravity.CENTER);
                ic.setBackground(Theme.round(Theme.inset(MainActivity.this), dp(10)));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(46), dp(40));
                ilp.rightMargin = dp(12);
                row.addView(ic, ilp);

                LinearLayout mid = new LinearLayout(MainActivity.this);
                mid.setOrientation(LinearLayout.VERTICAL);
                TextView h = tv(e.label, Theme.FS_TITLE, Theme.txt(MainActivity.this), Theme.medium());
                h.setMaxLines(1);
                h.setEllipsize(TextUtils.TruncateAt.END);
                mid.addView(h);
                String kl = e.kind == null ? "txt" : e.kind.toLowerCase(Locale.ROOT);
                String sub = ("html".equals(kl) || "htm".equals(kl)) ? "HTML 网页 · "
                        : "md".equals(kl) ? "Markdown · "
                        : ("json".equals(kl) || "jsonl".equals(kl)) ? "JSON 数据 · "
                        : "csv".equals(kl) ? "CSV 表格 · " : "文本 · ";
                sub += fmtSize(e.size);
                if (e.hits != null && !e.hits.isEmpty()) sub += " · " + e.hits.size() + " 处匹配";
                TextView st = tv(sub, Theme.FS_SMALL, Theme.faint(MainActivity.this), null);
                st.setMaxLines(1);
                mid.addView(st);
                LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                row.addView(mid, mp);

                TextView ar = tv("›", Theme.FS_BODY + 4, Theme.accent(MainActivity.this), null);
                row.addView(ar);

                LinearLayout wrap = new LinearLayout(MainActivity.this);
                wrap.setPadding(0, dp(3), 0, dp(3));
                wrap.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                wrap.setOnClickListener(x -> openExpFile(e));
                return wrap;
            }
        });
        v.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return v;
    }

    // ---- 导出文件搜索（文件名过滤 + 内容扫描） ----
    private String expQuery = "";
    private final ArrayList<ExpFile> expShown = new ArrayList<>();
    private ListView expListView;
    private TextView expStatus;
    private int expSearchSeq = 0;

    private void applyExpFilter() {
        expShown.clear();
        String q = expQuery == null ? "" : expQuery.trim().toLowerCase(Locale.ROOT);
        for (ExpFile e : expFiles) {
            if (q.isEmpty() || e.label.toLowerCase(Locale.ROOT).contains(q)
                    || e.name.toLowerCase(Locale.ROOT).contains(q)) {
                if (q.isEmpty()) e.hits = null;
                expShown.add(e);
            }
        }
    }

    private void refreshExpList() {
        if (expListView != null && expListView.getAdapter() instanceof BaseAdapter) {
            ((BaseAdapter) expListView.getAdapter()).notifyDataSetChanged();
        }
    }

    /** 内容搜索：后台扫描 exp 里每个文本文件，命中行记到 e.hits。 */
    private void searchExpContent(final String q) {
        final int seq = ++expSearchSeq;
        final String lower = q.toLowerCase(Locale.ROOT);
        final ArrayList<ExpFile> all = new ArrayList<>(expFiles);
        if (expStatus != null) {
            expStatus.setVisibility(View.VISIBLE);
            expStatus.setText("正在搜索文件内容…");
        }
        Thread t = new Thread(() -> {
            for (ExpFile e : all) {
                File f = new File(expDir(), e.name);
                ArrayList<String> hits = new ArrayList<>();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), StandardCharsets.UTF_8))) {
                    String line;
                    int ln = 0;
                    while ((line = r.readLine()) != null) {
                        ln++;
                        if (hits.size() < 60 && line.toLowerCase(Locale.ROOT).contains(lower)) {
                            hits.add(ln + ": " + line.trim());
                        }
                    }
                } catch (Throwable ignored) {}
                e.hits = hits.isEmpty() ? null : hits;
            }
            final int hitFiles = countHitFiles(all);
            mainH.post(() -> {
                if (seq != expSearchSeq) return;
                // 命中的文件排前面
                Collections.sort(expShown, (a, b) -> {
                    int ha = a.hits == null ? 0 : 1, hb = b.hits == null ? 0 : 1;
                    if (ha != hb) return hb - ha;
                    return 0;
                });
                refreshExpList();
                if (expStatus != null) {
                    expStatus.setVisibility(hitFiles > 0 ? View.VISIBLE : View.GONE);
                    if (hitFiles > 0) expStatus.setText("内容命中 " + hitFiles + " 个文件");
                }
            });
        }, "exp-search");
        t.setDaemon(true);
        t.start();
    }

    private static int countHitFiles(ArrayList<ExpFile> all) {
        int n = 0;
        for (ExpFile e : all) if (e.hits != null) n++;
        return n;
    }

    /** 打开导出的文件：HTML → WebView；TXT / MD / JSON / JSONL / CSV → 内置文本查看器（按格式渲染）。 */
    private void openExpFile(ExpFile e) {
        File f = new File(expDir(), e.name);
        if (!f.exists()) { toast("文件已不在：" + e.label); showTab(2); return; }
        String k = e.kind == null ? "txt" : e.kind.toLowerCase(Locale.ROOT);
        if ("html".equals(k) || "htm".equals(k)) openHtmlViewer(e.label, f);
        else openTextViewer(e.label, f, k);
    }

    /** 文件类型徽标文字 + 颜色。 */
    private String expKindLabel(String k) {
        if (k == null) return "TXT";
        switch (k.toLowerCase(Locale.ROOT)) {
            case "html": case "htm": return "网页";
            case "md": return "MD";
            case "json": return "JSON";
            case "jsonl": return "JSONL";
            case "csv": return "CSV";
            default: return "TXT";
        }
    }

    private int expKindColor(String k) {
        if (k == null) return Theme.green(this);
        switch (k.toLowerCase(Locale.ROOT)) {
            case "html": case "htm": return Theme.accent(this);
            case "md": return Theme.accent(this);
            case "json": case "jsonl": return Theme.amber(this);
            case "csv": return Theme.green(this);
            default: return Theme.green(this);
        }
    }

    private View readerOverlay;
    private WebView readerWeb;

    /** 关掉阅读器/WebView 覆盖层。返回 true 表示覆盖层本来开着。 */
    private boolean closeReader() {
        if (readerOverlay == null) return false;
        try {
            if (readerWeb != null) { readerWeb.destroy(); readerWeb = null; }
        } catch (Throwable ignored) {}
        try { root.removeView(readerOverlay); } catch (Throwable ignored) {}
        readerOverlay = null;
        return true;
    }

    private LinearLayout readerShell(String title, String sub) {
        closeReader();
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(Theme.bg(this));
        shell.setClickable(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(10), dp(16), dp(10));

        TextView back = tv("‹ 返回", Theme.FS_ACTION, Theme.accent(this), Theme.medium());
        back.setPadding(dp(6), dp(8), dp(10), dp(8));
        back.setOnClickListener(v -> closeReader());
        bar.addView(back);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        TextView tt = tv(title, Theme.FS_TITLE, Theme.txt(this), Theme.medium());
        tt.setMaxLines(1);
        tt.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(tt);
        if (sub != null) {
            TextView subTv = tv(sub, Theme.FS_MICRO, Theme.faint(this), null);
            mid.addView(subTv);
            shell.setTag(subTv);
        }
        bar.addView(mid, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        shell.addView(bar);
        shell.addView(hairline());
        return shell;
    }

    private void showOverlay(LinearLayout shell) {
        readerOverlay = shell;
        root.addView(shell, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ============================================================
    // 文本类导出文件的查看器（TXT / CSV / JSON / MD 共用）
    //   · 大文件不在主线程读（后台解析，完成后 post 刷新）
    //   · ListView 虚拟化渲染：只画屏幕内的行，几 MB 也不卡
    //   · 页内搜索：高亮命中 + 「◀ 上一处 / 下一处 ▶」跳转
    // ============================================================
    static final class TxtLine {
        static final int DAY = 0, MSG = 1, CONT = 2, HEAD = 3, RAW = 4;
        int kind;
        String time, name, text;
        String day;       // 所属日期（yyyy.MM.dd），来自最近一条 ——— 日期 ——— 分隔
        int rawLine;      // 原始行号（用于显示 / 跳转）
        // Markdown 块类型（md 模式下由 mdPrep 填）
        static final int MD_P = 0, MD_H1 = 1, MD_H2 = 2, MD_H3 = 3, MD_LI = 4, MD_QUOTE = 5,
                MD_CODE = 6, MD_HR = 7, MD_FENCE = 8;
        int mdKind;
    }

    /** 解析导出的 TXT：识别日期条 / 「HH:mm:ss  发送者：内容」 / 续行 / 表头。 */
    private static ArrayList<TxtLine> parseTxt(List<String> raw) {
        ArrayList<TxtLine> out = new ArrayList<>(raw.size());
        int n = 0;
        String curDay = null;
        for (String ln : raw) {
            n++;
            TxtLine t = new TxtLine();
            t.rawLine = n;
            t.text = ln;
            if (ln.startsWith("———") && ln.endsWith("———")) {
                t.kind = TxtLine.DAY;
                t.text = ln.replace("—", "").trim();
                curDay = t.text;
            } else if (ln.startsWith("════") || ln.startsWith(" 和「") || ln.startsWith(" 共 ")
                    || ln.startsWith("—— 本次导出")) {
                t.kind = TxtLine.HEAD;
                t.text = ln.trim();
            } else if (ln.length() > 9 && ln.charAt(2) == ':' && ln.charAt(5) == ':') {
                t.kind = TxtLine.MSG;
                t.time = ln.substring(0, 8);
                int cn = ln.indexOf('：', 8);
                if (cn < 0) cn = ln.indexOf(':', 8);
                if (cn > 8) { t.name = ln.substring(8, cn).trim(); t.text = ln.substring(cn + 1); }
                else { t.name = ""; t.text = ln.substring(8); }
            } else if (ln.startsWith("        ")) {
                t.kind = TxtLine.CONT;
                t.text = ln.trim();
            } else {
                t.kind = TxtLine.RAW;
                t.text = ln;
            }
            t.day = curDay;
            out.add(t);
        }
        return out;
    }

    /** 通用文本查看器（TXT 走 formatTxt；其它格式走 RAW 模式 + 等宽）。 */
    private void openTextViewer(String label, File f) {
        openTextViewer(label, f, "txt");
    }

    private void openTextViewer(final String label, final File f, final String kind) {
        final long size = f.length();
        LinearLayout shell = readerShell(label, fmtSize(f.length()) + " · 正在加载…");

        // ---- 工具条：页内搜索 + 上一处/下一处 + 字号 ----
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(dp(14), dp(6), dp(14), dp(6));
        final EditText q = new EditText(this);
        q.setHint(kind.equals("txt") ? "在聊天记录里搜索…" : "在文件里搜索…");
        q.setHintTextColor(Theme.faint(this));
        q.setTextColor(Theme.txt(this));
        q.setTextSize(TypedValue.COMPLEX_UNIT_SP, Theme.FS_BODY);
        q.setSingleLine(true);
        q.setBackground(Theme.roundStroked(Theme.high(this), Theme.edgeOn(this, Theme.high(this)),
                dp(20), dp(1)));
        q.setPadding(dp(14), dp(8), dp(14), dp(8));
        tools.addView(q, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        final TextView hitCount = tv("", Theme.FS_MICRO, Theme.faint(this), null);
        LinearLayout.LayoutParams hcp = new LinearLayout.LayoutParams(-2, -2);
        hcp.leftMargin = dp(6);
        tools.addView(hitCount, hcp);

        final TextView prev = tv("◀", Theme.FS_BODY, Theme.muted(this), Theme.medium());
        prev.setPadding(dp(8), dp(4), dp(8), dp(4));
        tools.addView(prev);
        final TextView next = tv("▶", Theme.FS_BODY, Theme.muted(this), Theme.medium());
        next.setPadding(dp(8), dp(4), dp(8), dp(4));
        tools.addView(next);

        final TextView minus = tv("A-", Theme.FS_MICRO, Theme.muted(this), Theme.medium());
        minus.setPadding(dp(6), dp(6), dp(6), dp(6));
        tools.addView(minus);
        final TextView plus = tv("A+", Theme.FS_MICRO, Theme.muted(this), Theme.medium());
        plus.setPadding(dp(6), dp(6), dp(6), dp(6));
        tools.addView(plus);
        final TextView tf = tv("时间", Theme.FS_MICRO, Theme.accent(this), Theme.medium());
        tf.setPadding(dp(8), dp(6), dp(6), dp(6));
        if ("txt".equals(kind)) tools.addView(tf);
        shell.addView(tools);
        shell.addView(hairline());

        final ListView lv = new ListView(this);
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setVerticalScrollBarEnabled(true);
        lv.setClipToPadding(false);
        lv.setPadding(dp(10), dp(6), dp(10), dp(30));
        lv.setTranscriptMode(ListView.TRANSCRIPT_MODE_DISABLED);
        // 关键：ListView 子项若不显式给 MATCH_PARENT，会被按内容测宽 → 靠右/gravity 全部失效
        
        if ("csv".equals(kind)) lv.setBackgroundColor(TxtAdapter.T_BG);   // 终端黑底
        shell.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        showOverlay(shell);

        // ---- 后台读 + 解析 ----
        final Thread t = new Thread(() -> {
            final ArrayList<String> raw = new ArrayList<>();
            long lines = 0;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8), 1 << 16)) {
                String line;
                while ((line = r.readLine()) != null) {
                    raw.add(line);
                    lines++;
                    if (raw.size() > 400000) break;   // 极端保护：40 万行封顶
                }
            } catch (Throwable err) {
                mainH.post(() -> toast("读不了这个文件：" + err));
                return;
            }
            final ArrayList<TxtLine> parsed = kind.equals("txt") ? parseTxt(raw) : rawToLines(raw);
            final long lineCount = lines;
            mainH.post(() -> {
                if (readerOverlay == null) return;   // 已关闭
                final TxtAdapter ad = new TxtAdapter(parsed, kind);
                lv.setAdapter(ad);
                setReaderSub(label, fmtSize(size) + " · " + lineCount + " 行");
                final float[] sp = {13f};
                minus.setOnClickListener(v -> {
                    sp[0] = Math.max(10f, sp[0] - 1f);
                    ad.setSp(sp[0]); ad.notifyDataSetChanged();
                });
                plus.setOnClickListener(v -> {
                    sp[0] = Math.min(22f, sp[0] + 1f);
                    ad.setSp(sp[0]); ad.notifyDataSetChanged();
                });

                final int[] hits = {0};
                final int[] cur = {-1};
                final ArrayList<Integer> hitPos = new ArrayList<>();
                final Runnable[] jump = {null};
                jump[0] = () -> {
                    if (hitPos.isEmpty()) return;
                    if (cur[0] < 0) cur[0] = 0;
                    final int pos = hitPos.get(cur[0] % hitPos.size());
                    ad.setFocusLine(pos);
                    ad.notifyDataSetChanged();
                    // 变高行：setSelection 常滚不到位，post 到布局后 setSelectionFromTop
                    lv.post(() -> {
                        lv.setSelectionFromTop(pos, dp(6));
                    });
                    lv.postDelayed(() -> {
                        View cv = lv.getChildAt(pos - lv.getFirstVisiblePosition());
                        if (cv != null) {
                            int dy = cv.getTop();
                            lv.smoothScrollBy(dy - dp(6), 120);
                        }
                    }, 60);
                    hitCount.setText((cur[0] % hitPos.size() + 1) + "/" + hitPos.size());
                };
                // 在当前列表（可能是时间筛选后的）里重算命中：改搜索词、改时间筛选都调它
                final Runnable recomputeHits = () -> {
                    String kw = q.getText().toString().trim();
                    ad.setQuery(kw);
                    hitPos.clear();
                    cur[0] = -1;
                    if (!kw.isEmpty()) {
                        String low = kw.toLowerCase(Locale.ROOT);
                        for (int i = 0; i < ad.rows.size() && hitPos.size() < 5000; i++) {
                            TxtLine tl = ad.rows.get(i);
                            if (tl.text != null && tl.text.toLowerCase(Locale.ROOT).contains(low)) {
                                hitPos.add(i);
                            }
                        }
                    }
                    hits[0] = hitPos.size();
                    hitCount.setText(kw.isEmpty() ? "" : (hits[0] == 0 ? "无命中" : hits[0] + " 处"));
                    ad.notifyDataSetChanged();
                    if (!kw.isEmpty() && hits[0] > 0) jump[0].run();
                };
                q.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
                    @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
                    @Override public void afterTextChanged(Editable s) {
                        recomputeHits.run();
                    }
                });
                // ---- 时间筛选（TXT）：按 yyyy.MM.dd 范围只保留该段的消息；空 = 不限 ----
                final String[] fr = {"", ""};   // 起 / 止
                final ArrayList<TxtLine> allParsed = parsed;
                final Runnable applyTimeFilter = () -> {
                    boolean on = !fr[0].isEmpty() || !fr[1].isEmpty();
                    if (!on) { ad.setRows(allParsed); }
                    else {
                        ArrayList<TxtLine> f2 = new ArrayList<>();
                        // 表头/前言（HEAD）保留
                        for (TxtLine tl : allParsed) {
                            if (tl.kind == TxtLine.HEAD) { f2.add(tl); continue; }
                            String d = tl.day;
                            if (d == null) continue;
                            if (!fr[0].isEmpty() && d.compareTo(fr[0]) < 0) continue;
                            if (!fr[1].isEmpty() && d.compareTo(fr[1]) > 0) continue;
                            f2.add(tl);
                        }
                        ad.setRows(f2);
                    }
                    lv.setSelection(0);
                    setReaderSub(label, fmtSize(size) + " · " + ad.getCount() + " 行" + (on ? "（筛选 " + (fr[0].isEmpty() ? "最早" : fr[0]) + " ~ " + (fr[1].isEmpty() ? "最新" : fr[1]) + "）" : ""));
                    // 时间筛选变了：用当前搜索词在新列表里重新算命中并跳过去（搜索词不清空）
                    recomputeHits.run();
                };
                tf.setOnClickListener(v -> {
                    final String[] pick = {"", ""};
                    final Runnable[] show = {null};
                    show[0] = () -> {
                        String[] labels = {"开始日期：" + (pick[0].isEmpty() ? "不限" : pick[0]),
                                           "结束日期：" + (pick[1].isEmpty() ? "不限" : pick[1]),
                                           "应用到列表", "清除筛选"};
                        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                                .setTitle("筛选时间")
                                .setItems(labels, (d, which) -> {
                                    if (which == 0 || which == 1) {
                                        int[] ymd = which == 0 ? parseYmd(pick[0]) : parseYmd(pick[1]);
                                        new android.app.DatePickerDialog(this,
                                                (vv, yy, mm, dd) -> {
                                                    String s2 = String.format(Locale.US, "%04d.%02d.%02d", yy, mm + 1, dd);
                                                    pick[which] = s2;
                                                    show[0].run();
                                                }, ymd[0], ymd[1] - 1, ymd[2]).show();
                                    } else if (which == 2) {
                                        fr[0] = pick[0]; fr[1] = pick[1];
                                        applyTimeFilter.run();
                                    } else {
                                        pick[0] = ""; pick[1] = ""; fr[0] = ""; fr[1] = "";
                                        applyTimeFilter.run();
                                    }
                                }).show();
                    };
                    show[0].run();
                });

                prev.setOnClickListener(v -> {
                    if (hitPos.isEmpty()) return;
                    cur[0] = (cur[0] - 1 + hitPos.size()) % hitPos.size();
                    jump[0].run();
                });
                next.setOnClickListener(v -> {
                    if (hitPos.isEmpty()) return;
                    cur[0] = (cur[0] + 1) % hitPos.size();
                    jump[0].run();
                });
            });
        }, "txt-viewer");
        t.setDaemon(true);
        t.start();
    }

    private static ArrayList<TxtLine> rawToLines(List<String> raw) {
        ArrayList<TxtLine> out = new ArrayList<>(raw.size());
        int n = 0;
        for (String ln : raw) {
            n++;
            TxtLine t = new TxtLine();
            t.kind = TxtLine.RAW;
            t.text = ln;
            t.rawLine = n;
            out.add(t);
        }
        return out;
    }

    /** 简易 CSV 切列（支持双引号内的逗号与 "" 转义）。 */
    private static String[] splitCsv(String line) {
        ArrayList<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQ = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQ) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                    else inQ = false;
                } else cur.append(ch);
            } else if (ch == '"') inQ = true;
            else if (ch == ',') { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    /** JSON 行着色：key 淡灰、string 值绿色、数字橙色、标点暗色。 */
    private void paintJsonLine(android.text.SpannableStringBuilder sb, String line) {
        int colKey = Theme.muted(this), colStr = Theme.green(this),
                colNum = Theme.amber(this), colPun = Theme.faint(this);
        int i = 0, n = line.length();
        while (i < n) {
            char c = line.charAt(i);
            if (c == '"') {
                int j = i + 1;
                while (j < n) {
                    if (line.charAt(j) == '\\') { j += 2; continue; }
                    if (line.charAt(j) == '"') break;
                    j++;
                }
                int end = Math.min(n, j + 1);
                // 看后面是不是冒号 → 是 key
                int k = end;
                while (k < n && line.charAt(k) == ' ') k++;
                boolean isKey = k < n && line.charAt(k) == ':';
                int st = sb.length();
                sb.append(line, i, end);
                sb.setSpan(new android.text.style.ForegroundColorSpan(isKey ? colKey : colStr),
                        st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = end;
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                int j = i + 1;
                while (j < n && (line.charAt(j) == '.' || line.charAt(j) == 'e' || line.charAt(j) == 'E'
                        || line.charAt(j) == '+' || line.charAt(j) == '-'
                        || (line.charAt(j) >= '0' && line.charAt(j) <= '9'))) j++;
                int st = sb.length();
                sb.append(line, i, j);
                sb.setSpan(new android.text.style.ForegroundColorSpan(colNum),
                        st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = j;
            } else {
                int st = sb.length();
                sb.append(c);
                sb.setSpan(new android.text.style.ForegroundColorSpan(colPun),
                        st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i++;
            }
        }
    }

    /** 阅读器副标题更新。 */
    private void setReaderSub(String label, String sub) {
        if (readerOverlay == null) return;
        Object o = readerOverlay.getTag();
        if (o instanceof TextView) ((TextView) o).setText(sub);
    }

    /** 行适配器：把 TxtLine 渲染成带配色的行；搜索词高亮。 */
    private final class TxtAdapter extends BaseAdapter {
        ArrayList<TxtLine> rows;
        void setRows(ArrayList<TxtLine> r) { rows = r; }
        final String mode;
        float sp = 13f;
        String query = "";
        int focusLine = -1;

        TxtAdapter(ArrayList<TxtLine> rows, String mode) {
            this.rows = rows;
            this.mode = mode;
            if ("md".equals(mode)) mdPrep();
        }
        void setSp(float v) { sp = v; }
        void setQuery(String q) { query = q == null ? "" : q; }
        void setFocusLine(int p) { focusLine = p; }

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }

        /** 一条消息的气泡式渲染：上行「时间  发送者」，下行内容气泡（自己=强调色）。 */
        View buildMsgView(TxtLine t, int pos, float sp) {
            boolean mine = "我".equals(t.name == null ? "" : t.name.trim());
            // 根用 FrameLayout（撑满行宽）+ 子项 LayoutParams.gravity 决定靠左/靠右
            // —— LinearLayout.setGravity 在 ListView 子项里不生效，试过多种写法都失败
            int screenW = getResources().getDisplayMetrics().widthPixels;
            FrameLayout rowRoot = new FrameLayout(MainActivity.this);
            rowRoot.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(6), dp(3), dp(6), dp(3));
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    mine ? Gravity.END : Gravity.START);
            rowRoot.addView(wrap, rlp);

            // 头部：时间 + 名字
            android.text.SpannableStringBuilder h = new android.text.SpannableStringBuilder();
            if (t.time != null) {
                h.append(t.time);
                h.setSpan(new android.text.style.ForegroundColorSpan(Theme.faint(MainActivity.this)),
                        0, h.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                h.setSpan(new android.text.style.TypefaceSpan("monospace"),
                        0, h.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (t.name != null && !t.name.isEmpty()) {
                int st = h.length();
                h.append(h.length() > 0 ? "  " : "").append(t.name);
                h.setSpan(new android.text.style.ForegroundColorSpan(
                                mine ? Theme.accent(MainActivity.this) : Theme.muted(MainActivity.this)),
                        st, h.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                h.setSpan(new android.text.style.StyleSpan(Typeface.BOLD),
                        st, h.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            TextView head = new TextView(MainActivity.this);
            head.setText(h);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            head.setPadding(dp(4), 0, dp(4), dp(3));
            wrap.addView(head);

            // 内容气泡
            android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(
                    t.text == null ? "" : t.text);
            if (query != null && !query.isEmpty()) {
                String low = b.toString().toLowerCase(Locale.ROOT);
                String kw = query.toLowerCase(Locale.ROOT);
                int from = 0;
                while (true) {
                    int p = low.indexOf(kw, from);
                    if (p < 0) break;
                    b.setSpan(new android.text.style.BackgroundColorSpan(
                                    Theme.withAlpha(Theme.amber(MainActivity.this), 0x66)),
                            p, p + kw.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    from = p + kw.length();
                }
            }
            TextView body = new TextView(MainActivity.this);
            body.setText(b);
            body.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            body.setTextColor(Theme.txt(MainActivity.this));
            body.setLineSpacing(dp(4), 1.22f);
            body.setPadding(dp(12), dp(8), dp(12), dp(8));
            body.setMaxWidth((int) (screenW * 0.72f));
            if (mine) {
                body.setBackground(Theme.roundStroked(Theme.accentBg(MainActivity.this),
                        Theme.withAlpha(Theme.accent(MainActivity.this), 0x55), dp(14), dp(1)));
            } else {
                body.setBackground(Theme.roundStroked(Theme.card(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)), dp(14), dp(1)));
            }
            body.setTextIsSelectable(true);
            if (pos == focusLine) {
                body.setBackground(Theme.round(Theme.accentBg(MainActivity.this), dp(14)));
            }
            wrap.addView(body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return rowRoot;
        }

        /** 预处理：按 ``` 代码围栏标记代码块行。 */
        void mdPrep() {
            boolean inCode = false;
            for (TxtLine t : rows) {
                String x = t.text == null ? "" : t.text;
                if (x.trim().startsWith("```")) {
                    t.mdKind = TxtLine.MD_FENCE;
                    inCode = !inCode;
                    continue;
                }
                if (inCode) { t.mdKind = TxtLine.MD_CODE; continue; }
                String tx = x.trim();
                if (tx.startsWith("# ")) t.mdKind = TxtLine.MD_H1;
                else if (tx.startsWith("## ")) t.mdKind = TxtLine.MD_H2;
                else if (tx.startsWith("### ") || tx.startsWith("#### ")) t.mdKind = TxtLine.MD_H3;
                else if (tx.equals("---") || tx.equals("***") || tx.matches("-{3,}")) t.mdKind = TxtLine.MD_HR;
                else if (tx.startsWith("> ")) t.mdKind = TxtLine.MD_QUOTE;
                else if (tx.startsWith("- ") || tx.startsWith("* ") || tx.matches("\\d+\\.\\s.*")) t.mdKind = TxtLine.MD_LI;
                else t.mdKind = TxtLine.MD_P;
            }
        }

        /** 行内 Markdown：**粗体**、`代码`、[文字](链接)、*斜体*。 */
        void mdInline(android.text.SpannableStringBuilder sb, String s, int col) {
            if (s == null || s.isEmpty()) return;
            int i = 0, n = s.length();
            while (i < n) {
                char c = s.charAt(i);
                if (c == '*' && i + 1 < n && s.charAt(i + 1) == '*') {
                    int j = s.indexOf("**", i + 2);
                    if (j > i + 2) {
                        int st = sb.length();
                        mdInline(sb, s.substring(i + 2, j), col);
                        sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), st, sb.length(),
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = j + 2;
                        continue;
                    }
                }
                if (c == '`') {
                    int j = s.indexOf('`', i + 1);
                    if (j > i + 1) {
                        int st = sb.length();
                        sb.append(s, i + 1, j);
                        sb.setSpan(new android.text.style.TypefaceSpan("monospace"), st, sb.length(),
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        sb.setSpan(new android.text.style.ForegroundColorSpan(Theme.accent(MainActivity.this)),
                                st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        sb.setSpan(new android.text.style.BackgroundColorSpan(
                                        Theme.withAlpha(Theme.accent(MainActivity.this), 0x22)),
                                st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = j + 1;
                        continue;
                    }
                }
                if (c == '[') {
                    int rb = s.indexOf(']', i + 1);
                    if (rb > i + 1 && rb + 1 < n && s.charAt(rb + 1) == '(') {
                        int rp = s.indexOf(')', rb + 2);
                        if (rp > rb + 2) {
                            int st = sb.length();
                            sb.append(s, i + 1, rb);
                            sb.setSpan(new android.text.style.ForegroundColorSpan(
                                            Theme.accent(MainActivity.this)),
                                    st, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            sb.setSpan(new android.text.style.UnderlineSpan(), st, sb.length(),
                                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            i = rp + 1;
                            continue;
                        }
                    }
                }
                if (c == '*' && i + 1 < n && s.charAt(i + 1) != ' ') {
                    int j = s.indexOf('*', i + 1);
                    if (j > i + 1) {
                        int st = sb.length();
                        mdInline(sb, s.substring(i + 1, j), col);
                        sb.setSpan(new android.text.style.StyleSpan(Typeface.ITALIC), st, sb.length(),
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        i = j + 1;
                        continue;
                    }
                }
                sb.append(c);
                i++;
            }
        }

        /** JSON 一行（一个对象）→ 卡片：头部 chat/sender/time + 字段表，等宽字体。 */
        View buildJsonView(TxtLine t, int pos, float sp) {
            String x = t.text == null ? "" : t.text.trim();
            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(12), dp(2), dp(12), dp(2));
            if (x.isEmpty() || x.equals("[") || x.equals("]") || x.equals("{") || x.equals("}")) {
                View sp0 = new View(MainActivity.this);
                wrap.addView(sp0, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(4)));
                return wrap;
            }
            org.json.JSONObject o = null;
            if (x.startsWith("{")) {
                try { o = new org.json.JSONObject(x); } catch (Throwable ignored) {}
            }
            if (o == null) {
                // 不是 JSON 对象：退回原样着色文本
                android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
                paintJsonLine(sb, t.text == null ? "" : t.text);
                TextView raw = new TextView(MainActivity.this);
                raw.setText(sb);
                raw.setTypeface(Theme.mono());
                raw.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp - 1f);
                raw.setPadding(dp(8), dp(2), dp(8), dp(2));
                wrap.addView(raw, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return wrap;
            }

            int accent = Theme.accent(MainActivity.this), muted = Theme.muted(MainActivity.this),
                    faint = Theme.faint(MainActivity.this), green = Theme.green(MainActivity.this),
                    amber = Theme.amber(MainActivity.this), pink = Theme.pink(MainActivity.this),
                    txt = Theme.txt(MainActivity.this);

            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(8), dp(12), dp(8));
            card.setBackground(Theme.roundStroked(Theme.card(MainActivity.this),
                    Theme.edgeOn(MainActivity.this, Theme.card(MainActivity.this)), dp(12), dp(1)));

            // 头部：序号 + chat · sender · 时间
            String chat = o.optString("chat", "");
            String sender = o.optString("sender", "");
            long time = o.optLong("time", 0);
            String ts = time > 0 ? new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
                    .format(new java.util.Date(time * 1000L)) : "";
            android.text.SpannableStringBuilder h = new android.text.SpannableStringBuilder();
            int st = h.length();
            h.append(String.format(Locale.US, "#%04d", t.rawLine == 0 ? pos : t.rawLine));
            h.setSpan(new android.text.style.ForegroundColorSpan(faint), st, h.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            h.setSpan(new android.text.style.TypefaceSpan("monospace"), st, h.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (!chat.isEmpty()) {
                st = h.length(); h.append("  ").append(chat);
                h.setSpan(new android.text.style.ForegroundColorSpan(accent), st, h.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                h.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), st, h.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (!sender.isEmpty()) {
                st = h.length(); h.append("  ").append(sender);
                h.setSpan(new android.text.style.ForegroundColorSpan(
                        "我".equals(sender) ? accent : muted), st, h.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (!ts.isEmpty()) {
                st = h.length(); h.append("  ").append(ts);
                h.setSpan(new android.text.style.ForegroundColorSpan(faint), st, h.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                h.setSpan(new android.text.style.TypefaceSpan("monospace"), st, h.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            TextView head = new TextView(MainActivity.this);
            head.setText(h);
            head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            card.addView(head);

            // 字段表：key 淡色等宽，值按类型着色
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = o.optString(k, "");
                android.text.SpannableStringBuilder line = new android.text.SpannableStringBuilder();
                int s0 = line.length();
                line.append(k);
                line.setSpan(new android.text.style.ForegroundColorSpan(faint), s0, line.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                line.setSpan(new android.text.style.TypefaceSpan("monospace"), s0, line.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                line.append("  ");
                Object raw = o.opt(k);
                int vc;
                if (raw instanceof Number) vc = amber;
                else if (raw instanceof Boolean) vc = pink;
                else if (raw == null) vc = faint;
                else vc = green;
                int s1 = line.length();
                line.append(v);
                line.setSpan(new android.text.style.ForegroundColorSpan(vc), s1, line.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (query != null && !query.isEmpty()) {
                    String low = line.toString().toLowerCase(Locale.ROOT);
                    String kw = query.toLowerCase(Locale.ROOT);
                    int from = 0;
                    while (true) {
                        int p0 = low.indexOf(kw, from);
                        if (p0 < 0) break;
                        line.setSpan(new android.text.style.BackgroundColorSpan(
                                        Theme.withAlpha(amber, 0x66)), p0, p0 + kw.length(),
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        from = p0 + kw.length();
                    }
                }
                TextView fv = new TextView(MainActivity.this);
                fv.setText(line);
                fv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp - 1f);
                fv.setLineSpacing(dp(2), 1.15f);
                fv.setPadding(0, dp(2), 0, dp(2));
                fv.setTextIsSelectable(true);
                card.addView(fv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            if (pos == focusLine) card.setBackground(Theme.round(Theme.accentBg(MainActivity.this), dp(12)));
            wrap.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }

        /** CSV 终端风配色（固定深色，不跟主题走） */
        static final int T_BG = 0xFF05090B, T_FG = 0xFF3BFF9B, T_CY = 0xFF57E9FF,
                T_AM = 0xFFFFC46B, T_MG = 0xFFFF6BD5, T_DIM = 0xFF1F5E3E, T_TXT = 0xFFD7FFE9;

        /** CSV 行 → 终端风一行（黑底等宽，字段着色，行号 + 框线）。 */
        View buildCsvView(TxtLine t, int pos, float sp) {
            String[] pcs = splitCsv(t.text == null ? "" : t.text);
            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setBackgroundColor(T_BG);
            wrap.setPadding(dp(6), 0, dp(6), 0);

            boolean header = pos == 0 || (pcs.length >= 6 && "chat".equalsIgnoreCase(pcs[0].trim()));

            if (header) {
                // 终端顶栏：╔══ CSV ══╗  标题 + 列头带框线
                TextView top = new TextView(MainActivity.this);
                android.text.SpannableStringBuilder hb = new android.text.SpannableStringBuilder();
                int st = hb.length();
                hb.append("▓▒░ TIMChatExport · CSV · TERMINAL ░▒▓");
                hb.setSpan(new android.text.style.ForegroundColorSpan(T_FG), st, hb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                hb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), st, hb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                top.setText(hb);
                top.setTypeface(Theme.mono());
                top.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(9f, sp - 2f));
                top.setPadding(dp(4), dp(10), dp(4), dp(4));
                wrap.addView(top);

                // 顶部双线 ═══════════════════════════════════
                View ln1 = new View(MainActivity.this);
                ln1.setBackgroundColor(T_FG);
                LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(2));
                lp1.topMargin = dp(2); lp1.bottomMargin = dp(2);
                wrap.addView(ln1, lp1);

                // 列头：│ chat │ chat_id │ time │ sender │ type │ text │
                TextView colh = new TextView(MainActivity.this);
                android.text.SpannableStringBuilder chb = new android.text.SpannableStringBuilder();
                String[] cols = {"chat", "chat_id", "time", "sender", "type", "text"};
                int[] ccol = {T_CY, T_DIM, T_FG, T_FG, T_MG, T_TXT};
                int b0 = chb.length();
                chb.append("│");
                chb.setSpan(new android.text.style.ForegroundColorSpan(T_DIM), b0, chb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                for (int i = 0; i < cols.length; i++) {
                    int a = chb.length();
                    chb.append(" ").append(cols[i]).append(" ");
                    chb.setSpan(new android.text.style.ForegroundColorSpan(ccol[i]), a, chb.length(),
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    chb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), a, chb.length(),
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    int d = chb.length();
                    chb.append("│");
                    chb.setSpan(new android.text.style.ForegroundColorSpan(T_DIM), d, chb.length(),
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                colh.setText(chb);
                colh.setTypeface(Theme.mono());
                colh.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(9f, sp - 1.5f));
                colh.setBackgroundColor(0xFF0A1A12);
                colh.setPadding(dp(2), dp(4), dp(2), dp(4));
                wrap.addView(colh, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                // 表头下分隔线
                View ln2 = new View(MainActivity.this);
                ln2.setBackgroundColor(T_DIM);
                wrap.addView(ln2, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                return wrap;
            }

            boolean mine = pcs.length >= 4 && "我".equals(pcs[3].trim());
            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
            // 行首竖条：自己=亮青，他人=暗绿
            int st0 = sb.length();
            sb.append("▌");
            sb.setSpan(new android.text.style.ForegroundColorSpan(mine ? T_CY : T_DIM), st0, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            // 行号（原始行号，amber）
            int st1 = sb.length();
            sb.append(String.format(Locale.US, "%04d ", t.rawLine == 0 ? pos : t.rawLine));
            sb.setSpan(new android.text.style.ForegroundColorSpan(T_AM), st1, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            // 提示符
            int st2 = sb.length();
            sb.append("> ");
            sb.setSpan(new android.text.style.ForegroundColorSpan(T_FG), st2, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            // 字段 0..5：chat│chat_id│time│sender│type│text
            int n = pcs.length;
            for (int ci = 0; ci < n; ci++) {
                String field = pcs[ci];
                int col;
                if (ci == 0) col = T_CY;
                else if (ci == 1) col = T_DIM;
                else if (ci == 2) col = T_FG;
                else if (ci == 3) col = mine ? T_CY : T_FG;
                else if (ci == 4) col = T_MG;
                else col = T_TXT;
                int st = sb.length();
                sb.append(field);
                sb.setSpan(new android.text.style.ForegroundColorSpan(col), st, sb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (ci == 3) sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), st, sb.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (ci != n - 1) {
                    int sp0 = sb.length();
                    sb.append("│");
                    sb.setSpan(new android.text.style.ForegroundColorSpan(T_DIM), sp0, sb.length(),
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            // 搜索高亮（在拼接后的文本上二次上色）
            if (query != null && !query.isEmpty()) {
                String low = sb.toString().toLowerCase(Locale.ROOT);
                String kw = query.toLowerCase(Locale.ROOT);
                int from = 0;
                while (true) {
                    int p0 = low.indexOf(kw, from);
                    if (p0 < 0) break;
                    sb.setSpan(new android.text.style.BackgroundColorSpan(0xAAFFC46B),
                            p0, p0 + kw.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    from = p0 + kw.length();
                }
            }
            TextView row = new TextView(MainActivity.this);
            row.setText(sb);
            row.setTypeface(Theme.mono());
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(9f, sp - 1.5f));
            row.setLineSpacing(dp(3), 1.2f);
            row.setTextIsSelectable(true);
            row.setPadding(dp(2), dp(5), dp(2), dp(5));
            if (pos == focusLine) row.setBackgroundColor(0x33FFC46B);
            wrap.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // 分隔线（暗绿）
            View sep = new View(MainActivity.this);
            sep.setBackgroundColor(0xFF0E2418);
            wrap.addView(sep, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            return wrap;
        }

        View buildMdListItem(String str, float f) {
            int iIndexOf;
            String strSubstring;
            int iIndexOf2;
            if (!str.startsWith("- ")) {
                return null;
            }
            String strTrim = str.substring(2).trim();
            if (!strTrim.startsWith("`") || (iIndexOf = strTrim.indexOf(96, 1)) < 0) {
                return null;
            }
            String strSubstring2 = strTrim.substring(1, iIndexOf);
            String strTrim2 = strTrim.substring(iIndexOf + 1).trim();
            if (!strTrim2.startsWith("**") || (iIndexOf2 = strTrim2.indexOf("**", 2)) <= 2) {
                strSubstring = "";
            } else {
                strSubstring = strTrim2.substring(2, iIndexOf2);
                strTrim2 = strTrim2.substring(iIndexOf2 + 2).trim();
            }
            if (strTrim2.startsWith("：") || strTrim2.startsWith(":")) {
                strTrim2 = strTrim2.substring(1);
            }
            boolean zEquals = "我".equals(strSubstring);
            int i = MainActivity.this.getResources().getDisplayMetrics().widthPixels;
            FrameLayout frameLayout = new FrameLayout(MainActivity.this);
            frameLayout.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
            LinearLayout linearLayout = new LinearLayout(MainActivity.this);
            linearLayout.setOrientation(1);
            linearLayout.setPadding(MainActivity.this.dp(10.0f), MainActivity.this.dp(2.0f), MainActivity.this.dp(10.0f), MainActivity.this.dp(2.0f));
            frameLayout.addView(linearLayout, new FrameLayout.LayoutParams(-2, -2, zEquals ? 8388613 : 8388611));
            SpannableStringBuilder spannableStringBuilder = new SpannableStringBuilder();
            if (!strSubstring2.isEmpty()) {
                spannableStringBuilder.append((CharSequence) strSubstring2);
                spannableStringBuilder.setSpan(new ForegroundColorSpan(Theme.faint(MainActivity.this)), 0, spannableStringBuilder.length(), 33);
                spannableStringBuilder.setSpan(new TypefaceSpan("monospace"), 0, spannableStringBuilder.length(), 33);
            }
            if (!strSubstring.isEmpty()) {
                int length = spannableStringBuilder.length();
                spannableStringBuilder.append((CharSequence) (spannableStringBuilder.length() > 0 ? "  " : "")).append((CharSequence) strSubstring);
                MainActivity mainActivity = MainActivity.this;
                spannableStringBuilder.setSpan(new ForegroundColorSpan(zEquals ? Theme.accent(mainActivity) : Theme.muted(mainActivity)), length, spannableStringBuilder.length(), 33);
                spannableStringBuilder.setSpan(new StyleSpan(1), length, spannableStringBuilder.length(), 33);
            }
            if (spannableStringBuilder.length() > 0) {
                TextView textView = new TextView(MainActivity.this);
                textView.setText(spannableStringBuilder);
                textView.setTextSize(2, 10.5f);
                textView.setPadding(MainActivity.this.dp(4.0f), 0, MainActivity.this.dp(4.0f), MainActivity.this.dp(2.0f));
                linearLayout.addView(textView);
            }
            SpannableStringBuilder spannableStringBuilder2 = new SpannableStringBuilder();
            mdInline(spannableStringBuilder2, strTrim2, Theme.txt(MainActivity.this));
            TextView textView2 = new TextView(MainActivity.this);
            textView2.setText(spannableStringBuilder2);
            textView2.setTextSize(2, f);
            textView2.setTextColor(Theme.txt(MainActivity.this));
            textView2.setLineSpacing(MainActivity.this.dp(3.0f), 1.2f);
            textView2.setPadding(MainActivity.this.dp(12.0f), MainActivity.this.dp(7.0f), MainActivity.this.dp(12.0f), MainActivity.this.dp(7.0f));
            textView2.setMaxWidth((int) (i * 0.72f));
            if (zEquals) {
                textView2.setBackground(Theme.roundStroked(Theme.accentBg(MainActivity.this), Theme.withAlpha(Theme.accent(MainActivity.this), 85), MainActivity.this.dp(14.0f), MainActivity.this.dp(1.0f)));
            } else {
                int iCard = Theme.card(MainActivity.this);
                MainActivity mainActivity2 = MainActivity.this;
                textView2.setBackground(Theme.roundStroked(iCard, Theme.edgeOn(mainActivity2, Theme.card(mainActivity2)), MainActivity.this.dp(14.0f), MainActivity.this.dp(1.0f)));
            }
            textView2.setTextIsSelectable(true);
            linearLayout.addView(textView2, new LinearLayout.LayoutParams(-2, -2));
            return frameLayout;
        }

        /** Markdown 行 → View。 */
        View buildMdView(TxtLine t, int pos, float sp) {
            String x = t.text == null ? "" : t.text;
            int k = t.mdKind;
            int accent = Theme.accent(MainActivity.this), txt = Theme.txt(MainActivity.this),
                    faint = Theme.faint(MainActivity.this), muted = Theme.muted(MainActivity.this);
            LinearLayout wrap = new LinearLayout(MainActivity.this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(dp(10), dp(1), dp(10), dp(1));

            if (k == TxtLine.MD_FENCE) return wrap;            // 代码围栏行本身不显示
            if (k == TxtLine.MD_HR) {
                View line = new View(MainActivity.this);
                line.setBackgroundColor(Theme.line(MainActivity.this));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                lp.topMargin = dp(10); lp.bottomMargin = dp(10);
                wrap.addView(line, lp);
                return wrap;
            }
            if (k == TxtLine.MD_CODE) {
                TextView code = new TextView(MainActivity.this);
                code.setText(x);
                code.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp - 1f);
                code.setTypeface(Theme.mono());
                code.setTextColor(Theme.green(MainActivity.this));
                code.setBackgroundColor(Theme.withAlpha(Theme.green(MainActivity.this), 0x12));
                code.setPadding(dp(10), dp(3), dp(10), dp(3));
                wrap.addView(code, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return wrap;
            }

            // 空行（段落间距）压缩成很矮的一条，不浪费整屏
            if (k == TxtLine.MD_P && x.trim().isEmpty()) {
                View sp0 = new View(MainActivity.this);
                wrap.addView(sp0, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
                return wrap;
            }
            // 以 "- `time`" 开头的消息行：按聊天版式排列（时间 mono 淡色、名字强调查、正文）
            if (k == TxtLine.MD_LI) {
                View li = buildMdListItem(x.trim(), sp);
                if (li != null) return li;
            }

            android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
            float size = sp;
            String body = x;
            int col = txt;
            boolean medium = false;
            boolean quote = false;
            if (k == TxtLine.MD_H1) {
                body = x.trim().substring(2);
                size = 21f; col = accent;
                sb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), 0, 0, 0);
            } else if (k == TxtLine.MD_H2) {
                body = x.trim().substring(3);
                size = 17.5f; col = accent;
            } else if (k == TxtLine.MD_H3) {
                String t2 = x.trim();
                body = t2.substring(t2.startsWith("#### ") ? 5 : 4);
                size = 15f; col = txt;
            } else if (k == TxtLine.MD_QUOTE) {
                body = x.trim().substring(2);
                col = muted; quote = true;
            } else if (k == TxtLine.MD_LI) {
                body = x.trim().matches("\\d+\\.\\s.*") ? x.trim() : "•  " + x.trim().substring(2);
                col = txt;
            } else {
                col = (x.trim().isEmpty()) ? faint : txt;
            }
            mdInline(sb, body, col);
            if (query != null && !query.isEmpty()) {
                String low = sb.toString().toLowerCase(Locale.ROOT);
                String kw = query.toLowerCase(Locale.ROOT);
                int from = 0;
                while (true) {
                    int p0 = low.indexOf(kw, from);
                    if (p0 < 0) break;
                    sb.setSpan(new android.text.style.BackgroundColorSpan(
                                    Theme.withAlpha(Theme.amber(MainActivity.this), 0x66)),
                            p0, p0 + kw.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    from = p0 + kw.length();
                }
            }
            TextView bodyV = new TextView(MainActivity.this);
            bodyV.setText(sb);
            bodyV.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
            bodyV.setLineSpacing(dp(4), 1.25f);
            bodyV.setTextColor(col);
            if (k == TxtLine.MD_H1 || k == TxtLine.MD_H2 || k == TxtLine.MD_H3) {
                bodyV.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                bodyV.setPadding(dp(4), dp(12), dp(4), dp(4));
            } else if (quote) {
                bodyV.setBackground(Theme.roundStroked(Theme.inset(MainActivity.this),
                        Theme.edgeOn(MainActivity.this, Theme.inset(MainActivity.this)), dp(8), dp(1)));
                bodyV.setPadding(dp(10), dp(6), dp(10), dp(6));
                LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                qlp.topMargin = dp(4); qlp.bottomMargin = dp(4);
                wrap.addView(bodyV, qlp);
                if (pos == focusLine) bodyV.setBackground(Theme.round(Theme.accentBg(MainActivity.this), dp(8)));
                bodyV.setTextIsSelectable(true);
                return wrap;
            } else if (k == TxtLine.MD_LI) {
                bodyV.setPadding(dp(14), dp(3), dp(4), dp(3));
            } else {
                bodyV.setPadding(dp(4), dp(4), dp(4), dp(4));
            }
            if (pos == focusLine) {
                bodyV.setBackground(Theme.round(Theme.accentBg(MainActivity.this), dp(8)));
            }
            bodyV.setTextIsSelectable(true);
            wrap.addView(bodyV, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return wrap;
        }

        @Override // android.widget.Adapter
        public View getView(int i, View view, ViewGroup viewGroup) {
            int i2;
            int i3;
            int iFaint;
            TxtLine txtLine = this.rows.get(i);
            LinearLayout linearLayout = new LinearLayout(MainActivity.this);
            linearLayout.setOrientation(1);
            linearLayout.setPadding(MainActivity.this.dp(4.0f), MainActivity.this.dp(1.0f), MainActivity.this.dp(4.0f), MainActivity.this.dp(1.0f));
            linearLayout.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
            if (txtLine.kind == 0) {
                TextView textViewTv = MainActivity.this.tv(txtLine.text, 10.0f, Theme.muted(MainActivity.this), Theme.medium());
                textViewTv.setGravity(17);
                textViewTv.setPadding(0, MainActivity.this.dp(10.0f), 0, MainActivity.this.dp(6.0f));
                linearLayout.addView(textViewTv);
                return linearLayout;
            }
            if (txtLine.kind == 3) {
                TextView textViewTv2 = MainActivity.this.tv(txtLine.text, 10.5f, Theme.faint(MainActivity.this), Theme.medium());
                textViewTv2.setPadding(MainActivity.this.dp(8.0f), MainActivity.this.dp(4.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(4.0f));
                linearLayout.addView(textViewTv2);
                return linearLayout;
            }
            if ("txt".equals(this.mode) && txtLine.kind == 1) {
                return buildMsgView(txtLine, i, this.sp);
            }
            if ("md".equals(this.mode)) {
                return buildMdView(txtLine, i, this.sp);
            }
            if ("csv".equals(this.mode) && txtLine.kind == 4) {
                return buildCsvView(txtLine, i, this.sp);
            }
            if (("json".equals(this.mode) || "jsonl".equals(this.mode)) && txtLine.kind == 4) {
                return buildJsonView(txtLine, i, this.sp);
            }
            SpannableStringBuilder spannableStringBuilder = new SpannableStringBuilder();
            int iFaint2 = Theme.faint(MainActivity.this);
            int i4 = 3;
            int iAccent = Theme.accent(MainActivity.this);
            int iTxt = Theme.txt(MainActivity.this);
            int iMuted = Theme.muted(MainActivity.this);
            boolean z = "json".equals(this.mode) || "jsonl".equals(this.mode) || "csv".equals(this.mode);
            if ("csv".equals(this.mode) && txtLine.kind == 4) {
                String[] strArrSplitCsv = MainActivity.splitCsv(txtLine.text == null ? "" : txtLine.text);
                if (i == 0 || (strArrSplitCsv.length >= 6 && "chat".equalsIgnoreCase(strArrSplitCsv[0].trim()))) {
                    TextView textViewTv3 = MainActivity.this.tv(txtLine.text == null ? "" : txtLine.text, 10.5f, Theme.faint(MainActivity.this), Theme.mono());
                    textViewTv3.setPadding(MainActivity.this.dp(8.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(4.0f));
                    linearLayout.addView(textViewTv3);
                    return linearLayout;
                }
                if (strArrSplitCsv.length >= 6) {
                    SpannableStringBuilder spannableStringBuilder2 = new SpannableStringBuilder();
                    int length = spannableStringBuilder2.length();
                    spannableStringBuilder2.append((CharSequence) strArrSplitCsv[2]);
                    spannableStringBuilder2.setSpan(new ForegroundColorSpan(Theme.faint(MainActivity.this)), length, spannableStringBuilder2.length(), 33);
                    spannableStringBuilder2.setSpan(new TypefaceSpan("monospace"), length, spannableStringBuilder2.length(), 33);
                    int length2 = spannableStringBuilder2.length();
                    spannableStringBuilder2.append((CharSequence) "  ").append((CharSequence) strArrSplitCsv[3]).append((CharSequence) "：");
                    spannableStringBuilder2.setSpan(new ForegroundColorSpan(Theme.accent(MainActivity.this)), length2, spannableStringBuilder2.length(), 33);
                    spannableStringBuilder2.setSpan(new StyleSpan(1), length2, spannableStringBuilder2.length(), 33);
                    int length3 = spannableStringBuilder2.length();
                    spannableStringBuilder2.append((CharSequence) "[").append((CharSequence) strArrSplitCsv[4]).append((CharSequence) "]");
                    spannableStringBuilder2.setSpan(new ForegroundColorSpan(Theme.faint(MainActivity.this)), length3, spannableStringBuilder2.length(), 33);
                    TextView textView = new TextView(MainActivity.this);
                    textView.setText(spannableStringBuilder2);
                    textView.setTextSize(2, 10.5f);
                    textView.setPadding(MainActivity.this.dp(8.0f), MainActivity.this.dp(4.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(2.0f));
                    linearLayout.addView(textView);
                    TextView textView2 = new TextView(MainActivity.this);
                    textView2.setText(strArrSplitCsv[5]);
                    textView2.setTextSize(2, this.sp);
                    textView2.setTextColor(Theme.txt(MainActivity.this));
                    textView2.setLineSpacing(MainActivity.this.dp(3.0f), 1.2f);
                    textView2.setPadding(MainActivity.this.dp(8.0f), 0, MainActivity.this.dp(8.0f), MainActivity.this.dp(4.0f));
                    String str = this.query;
                    if (str != null && !str.isEmpty()) {
                        String lowerCase = textView2.getText().toString().toLowerCase(Locale.ROOT);
                        String lowerCase2 = this.query.toLowerCase(Locale.ROOT);
                        int length4 = 0;
                        while (true) {
                            int iIndexOf = lowerCase.indexOf(lowerCase2, length4);
                            if (iIndexOf < 0) {
                                break;
                            }
                            SpannableString spannableString = new SpannableString(textView2.getText());
                            spannableString.setSpan(new BackgroundColorSpan(Theme.withAlpha(Theme.amber(MainActivity.this), 102)), iIndexOf, lowerCase2.length() + iIndexOf, 33);
                            textView2.setText(spannableString);
                            length4 = iIndexOf + lowerCase2.length();
                        }
                    }
                    linearLayout.addView(textView2);
                    return linearLayout;
                }
                int i5 = 0;
                while (i5 < strArrSplitCsv.length) {
                    int length5 = spannableStringBuilder.length();
                    spannableStringBuilder.append((CharSequence) strArrSplitCsv[i5]);
                    if (i5 == 0) {
                        iFaint = Theme.accent(MainActivity.this);
                        i3 = i4;
                    } else {
                        i3 = i4;
                        if (i5 == i3) {
                            iFaint = Theme.txt(MainActivity.this);
                        } else if (i5 == 4) {
                            iFaint = Theme.muted(MainActivity.this);
                        } else {
                            iFaint = Theme.faint(MainActivity.this);
                        }
                    }
                    spannableStringBuilder.setSpan(new ForegroundColorSpan(iFaint), length5, spannableStringBuilder.length(), 33);
                    if (i5 != strArrSplitCsv.length - 1) {
                        int length6 = spannableStringBuilder.length();
                        spannableStringBuilder.append((CharSequence) " ");
                        spannableStringBuilder.setSpan(new ForegroundColorSpan(Theme.withAlpha(Theme.faint(MainActivity.this), 128)), length6, spannableStringBuilder.length(), 33);
                    }
                    i5++;
                    i4 = i3;
                }
            } else if (("jsonl".equals(this.mode) || "json".equals(this.mode)) && txtLine.kind == 4) {
                MainActivity.this.paintJsonLine(spannableStringBuilder, txtLine.text == null ? "" : txtLine.text);
            } else if (txtLine.kind == 1) {
                spannableStringBuilder.append((CharSequence) (txtLine.time == null ? "" : txtLine.time));
                if (!spannableStringBuilder.toString().isEmpty()) {
                    spannableStringBuilder.setSpan(new ForegroundColorSpan(iFaint2), 0, spannableStringBuilder.length(), 33);
                    spannableStringBuilder.setSpan(new TypefaceSpan("monospace"), 0, spannableStringBuilder.length(), 33);
                }
                if (txtLine.name != null && !txtLine.name.isEmpty()) {
                    int length7 = spannableStringBuilder.length();
                    spannableStringBuilder.append((CharSequence) "  ").append((CharSequence) txtLine.name).append((CharSequence) "：");
                    spannableStringBuilder.setSpan(new ForegroundColorSpan(iAccent), length7, spannableStringBuilder.length(), 33);
                    spannableStringBuilder.setSpan(new StyleSpan(1), length7, spannableStringBuilder.length(), 33);
                }
                spannableStringBuilder.append((CharSequence) (txtLine.text == null ? "" : txtLine.text));
            } else if (txtLine.kind == 2) {
                spannableStringBuilder.append((CharSequence) "\u3000\u3000\u3000").append((CharSequence) (txtLine.text == null ? "" : txtLine.text));
            } else {
                spannableStringBuilder.append((CharSequence) (txtLine.text == null ? "" : txtLine.text));
            }
            String str2 = this.query;
            if (str2 != null && !str2.isEmpty()) {
                String lowerCase3 = spannableStringBuilder.toString().toLowerCase(Locale.ROOT);
                String lowerCase4 = this.query.toLowerCase(Locale.ROOT);
                int length8 = 0;
                while (true) {
                    int iIndexOf2 = lowerCase3.indexOf(lowerCase4, length8);
                    if (iIndexOf2 < 0) {
                        break;
                    }
                    spannableStringBuilder.setSpan(new BackgroundColorSpan(Theme.withAlpha(Theme.amber(MainActivity.this), 102)), iIndexOf2, lowerCase4.length() + iIndexOf2, 33);
                    length8 = iIndexOf2 + lowerCase4.length();
                }
            }
            TextView textView3 = new TextView(MainActivity.this);
            textView3.setText(spannableStringBuilder);
            textView3.setTextSize(2, txtLine.kind == 1 ? this.sp : this.sp - 1.0f);
            if (txtLine.kind != 2) {
                i2 = 4;
                if (txtLine.kind == 4) {
                }
                textView3.setTextColor(iTxt);
                if (z || txtLine.kind == i2) {
                    textView3.setTypeface(Theme.mono());
                }
                textView3.setLineSpacing(MainActivity.this.dp(4.0f), 1.22f);
                textView3.setPadding(MainActivity.this.dp(8.0f), MainActivity.this.dp(2.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(2.0f));
                textView3.setTextIsSelectable(false);
                if (i == this.focusLine) {
                    textView3.setBackground(Theme.round(Theme.accentBg(MainActivity.this), MainActivity.this.dp(8.0f)));
                }
                linearLayout.addView(textView3, new LinearLayout.LayoutParams(-1, -2));
                return linearLayout;
            }
            i2 = 4;
            iTxt = iMuted;
            textView3.setTextColor(iTxt);
            if (z) {
                textView3.setTypeface(Theme.mono());
            } else {
                textView3.setTypeface(Theme.mono());
            }
            textView3.setLineSpacing(MainActivity.this.dp(4.0f), 1.22f);
            textView3.setPadding(MainActivity.this.dp(8.0f), MainActivity.this.dp(2.0f), MainActivity.this.dp(8.0f), MainActivity.this.dp(2.0f));
            textView3.setTextIsSelectable(false);
            if (i == this.focusLine) {
                textView3.setBackground(Theme.round(Theme.accentBg(MainActivity.this), MainActivity.this.dp(8.0f)));
            }
            linearLayout.addView(textView3, new LinearLayout.LayoutParams(-1, -2));
            return linearLayout;
        }
    }

    private View buildAboutPage() {
        ScrollView v = new ScrollView(this);
        v.setVerticalScrollBarEnabled(false);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(4), dp(16), dp(26));
        v.addView(page);
        String ver;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Throwable err) { ver = "1.1.0"; }

        page.addView(section("版本"));
        LinearLayout c1 = card();
        LinearLayout row1 = new LinearLayout(this);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout col1 = new LinearLayout(this);
        col1.setOrientation(LinearLayout.VERTICAL);
        col1.addView(tv("TIM 聊天记录导出", 16f, Theme.txt(this), Theme.medium()));
        col1.addView(tv("v" + ver + " · LSPosed 模块 · com.tencent.tim", 11f, Theme.faint(this), Theme.mono()));
        row1.addView(col1, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c1.addView(row1);
        TextView desc1 = body("把 TIM 本地数据库里的聊天记录解密并导出。全程在 TIM 进程内、本机完成：不联网、不上传、只读数据库。支持应用内直接浏览、选择性导出、多种格式与 ZIP 打包。", Theme.muted(this));
        desc1.setLineSpacing(dp(3), 1.2f);
        LinearLayout.LayoutParams dp1 = new LinearLayout.LayoutParams(-1, -2);
        dp1.topMargin = dp(10);
        c1.addView(desc1, dp1);
        page.addView(c1);

        page.addView(section("外观"));
        LinearLayout c2 = card();
        LinearLayout row2 = new LinearLayout(this);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout col2 = new LinearLayout(this);
        col2.setOrientation(LinearLayout.VERTICAL);
        col2.addView(tv("主题", 16f, Theme.txt(this), Theme.medium()));
        col2.addView(tv("跟随系统，或固定一种", 11f, Theme.faint(this), null));
        row2.addView(col2, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        c2.addView(row2);
        FlowLayout chips = new FlowLayout(this);
        chips.setGaps(dp(8), dp(8));
        String[][] modes = {{"0", "跟随系统"}, {"1", "浅色"}, {"2", "深色"}};
        for (int i = 0; i < modes.length; i++) {
            final int m = Integer.parseInt(modes[i][0]);
            chips.addView(chip(modes[i][1], themeMode == m, () -> { themeMode = m; Theme.mode = m; savePrefs(); showTab(3); }));
        }
        LinearLayout.LayoutParams dp2 = new LinearLayout.LayoutParams(-1, -2);
        dp2.topMargin = dp(12);
        c2.addView(chips, dp2);
        page.addView(c2);

        page.addView(section("TIM 内的入口"));
        LinearLayout c3 = card();
        LinearLayout row3 = new LinearLayout(this);
        row3.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout col3 = new LinearLayout(this);
        col3.setOrientation(LinearLayout.VERTICAL);
        col3.addView(tv("悬浮按钮「导出」", 16f, Theme.txt(this), Theme.medium()));
        col3.addView(tv("在 TIM 主界面右侧显示，点了直接打开这里", 11f, Theme.faint(this), null));
        row3.addView(col3, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(entryVisible);
        sw.setThumbTintList(android.content.res.ColorStateList.valueOf(entryVisible ? Theme.accent(this) : Theme.faint(this)));
        sw.setOnCheckedChangeListener((btn, checked) -> { entryVisible = checked; savePrefs(); applyChrome(); });
        row3.addView(sw);
        c3.addView(row3);
        TextView tip3 = tv("TIM 没在运行时，改动会在下次打开 TIM 时生效。", 10f, Theme.faint(this), null);
        LinearLayout.LayoutParams dp3 = new LinearLayout.LayoutParams(-1, -2);
        dp3.topMargin = dp(8);
        c3.addView(tip3, dp3);
        page.addView(c3);

        page.addView(section("导出位置"));
        LinearLayout c4 = card();
        c4.addView(tv("内部存储 / Download / TIMChatExport/", 12.5f, Theme.txt(this), Theme.mono()));
        TextView desc4 = body("· 按所选格式生成 TIMChatExport.html / .md / .txt / .json / .jsonl / .csv\n· 勾选 TXT 时 chats/ 每个会话一份\n· 勾选打包时生成 TIMChatExport-时间.zip\n· 勾选「同时导出媒体」时媒体复制到 media/，HTML 里直接显示图片 / 视频 / 语音\n· 勾选「增量导出」时只导出新消息并追加到已有文件，不再清空重来；取消勾选则为全量重导", Theme.muted(this));
        desc4.setLineSpacing(dp(3), 1.2f);
        LinearLayout.LayoutParams dp4 = new LinearLayout.LayoutParams(-1, -2);
        dp4.topMargin = dp(8);
        c4.addView(desc4, dp4);
        page.addView(c4);

        page.addView(section("更多项目 · wlmosv-png"));
        LinearLayout c5 = card();
        c5.setPadding(dp(16), dp(4), dp(16), dp(4));
        String[][] links = {{"WPAForge", "WPA / WPA2 密码审计与破解（需 Root）· 观测 / 审计 / 破解 / WPS / 局域网侦察", "https://github.com/wlmosv-png/wpaforge"},
                {"TGAutoSign", "Telegram 每日自动签到 · Xposed 模块 · libxposed API 102", "https://github.com/wlmosv-png/TGAutoSign"},
                {"ScreenBox", "Android 截图整理：本地 OCR 搜索、按内容归档", "https://github.com/wlmosv-png/ScreenBox"},
                {"apk-index", "本地 APK / AAR / DEX 结构索引 + MCP Server · 17 个工具", "https://github.com/wlmosv-png/apk-index"},
                {"GitHub 主页", "wlmosv-png · 全部开源项目", "https://github.com/wlmosv-png"}};
        for (int i = 0; i < links.length; i++) {
            final String url = links[i][2];
            LinearLayout linkRow = new LinearLayout(this);
            linkRow.setOrientation(LinearLayout.HORIZONTAL);
            linkRow.setGravity(Gravity.CENTER_VERTICAL);
            linkRow.setPadding(dp(2), dp(12), dp(2), dp(12));
            linkRow.setBackground(Theme.ripple(Theme.card(this), 0, dp(10), 0f));
            LinearLayout linkCol = new LinearLayout(this);
            linkCol.setOrientation(LinearLayout.VERTICAL);
            linkCol.addView(tv(links[i][0], 16f, Theme.txt(this), Theme.medium()));
            TextView sd = tv(links[i][1], 11f, Theme.faint(this), null);
            sd.setLineSpacing(dp(2), 1.15f);
            LinearLayout.LayoutParams sdp = new LinearLayout.LayoutParams(-1, -2);
            sdp.topMargin = dp(2);
            linkCol.addView(sd, sdp);
            linkRow.addView(linkCol, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView arrow = tv("↗", 16f, Theme.accent(this), null);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-2, -2);
            alp.leftMargin = dp(8);
            linkRow.addView(arrow, alp);
            linkRow.setOnClickListener(x -> openUrl(url));
            c5.addView(linkRow, new LinearLayout.LayoutParams(-1, -2));
            if (i < links.length - 1) {
                View sep = new View(this);
                sep.setBackgroundColor(Theme.lineOn(this, Theme.card(this)));
                c5.addView(sep, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
            }
        }
        page.addView(c5);

        // 操作
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, -2);
        blp.topMargin = dp(20);
        page.addView(btns, blp);

        Button refresh = actionButton("同步聊天列表", 1);
        refresh.setOnClickListener(x -> {
            syncFromTim();
            showTab(3);
        });
        btns.addView(refresh, lp(0, Theme.boxPx(this, 46), 1));

        Button clear = actionButton("清空本地缓存", 2);
        clear.setOnClickListener(x -> {
            clearViewCache();
            loadChats();
            toast("已清空应用内缓存");
            showTab(3);
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, Theme.boxPx(this, 46));
        clp.weight = 1;
        clp.leftMargin = dp(10);
        btns.addView(clear, clp);

        return v;
    }

    // ============================================================
    // 时间 / 数字格式
    // ============================================================
    private void openHtmlViewer(final String str, final File file) {
        LinearLayout linearLayout = readerShell(str, "HTML 网页 · " + fmtSize(file.length()) + " · 正在加载…");
        final WebView webView = new WebView(this);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setAllowFileAccess(true);
        webView.getSettings().setAllowFileAccessFromFileURLs(false);
        webView.getSettings().setAllowUniversalAccessFromFileURLs(false);
        webView.getSettings().setAllowContentAccess(true);
        webView.setBackgroundColor(Theme.bg(this));
        webView.setWebViewClient(new WebViewClient() {
            @Override // android.webkit.WebViewClient
            public boolean shouldOverrideUrlLoading(WebView webView2, WebResourceRequest webResourceRequest) {
                return false;
            }

            @Override // android.webkit.WebViewClient
            public WebResourceResponse shouldInterceptRequest(WebView webView2, WebResourceRequest webResourceRequest) {
                String string;
                int iIndexOf;
                Uri url = webResourceRequest.getUrl();
                if (url != null && (iIndexOf = (string = url.toString()).indexOf("/media/")) >= 0) {
                    String strSubstring = string.substring(iIndexOf + 7);
                    if (strSubstring.indexOf(47) >= 0) {
                        try {
                            File file2 = new File(new File(MainActivity.this.getCacheDir(), "timchat_view/media"), Uri.decode(strSubstring));
                            if (file2.isFile() && file2.length() > 0) {
                                return null;
                            }
                        } catch (Throwable unused) {
                        }
                        return MainActivity.this.serveStoredMedia(strSubstring);
                    }
                }
                return null;
            }

            @Override // android.webkit.WebViewClient
            public void onPageFinished(WebView webView2, String str2) {
                if (MainActivity.this.readerOverlay != null && MainActivity.this.readerWeb == webView) {
                    MainActivity.this.setReaderSub(str, "HTML 网页 · " + MainActivity.fmtSize(file.length()));
                }
                if (MainActivity.this.readerWeb == webView) {
                    try {
                        webView2.evaluateJavascript("try{if(location.hash){location.hash='';}if(window.__route){window.__route();}}catch(e){}", null);
                    } catch (Throwable unused) {
                    }
                }
            }
        });
        this.readerWeb = webView;
        linearLayout.addView(webView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        showOverlay(linearLayout);
        new Thread(new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda56
            @Override // java.lang.Runnable
            public final void run() {
                MainActivity.this.lambda$openHtmlViewer$0(file, webView);
            }
        }, "html-viewer").start();
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$openHtmlViewer$0(File file, final WebView webView) {
        try {
            File file2 = new File(getCacheDir(), "timchat_view");
            if (file2.exists()) {
                deleteTree(file2);
            }
            File file3 = new File(file2, "chats");
            file3.mkdirs();
            File file4 = new File(file2, "TIMChatExport.html");
            copyFile(file, file4);
            File[] fileArrListFiles = expDir().listFiles();
            if (fileArrListFiles != null) {
                for (File file5 : fileArrListFiles) {
                    String name = file5.getName();
                    if (name.startsWith("chats_") && name.endsWith(".html")) {
                        String strSubstring = name.substring(6);
                        if (strSubstring.indexOf(47) < 0 && strSubstring.indexOf("..") < 0) {
                            copyFile(file5, new File(file3, strSubstring));
                        }
                    }
                }
            }
            try {
                copyMediaToCache(file2);
            } catch (Throwable unused) {
            }
            final String str = "file://" + file4.getAbsolutePath();
            this.mainH.post(new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda1
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$openHtmlViewer$1(webView, str);
                }
            });
        } catch (Throwable th) {
            this.mainH.post(new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda2
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$openHtmlViewer$2(th);
                }
            });
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$openHtmlViewer$1(WebView webView, String str) {
        if (this.readerOverlay == null || this.readerWeb != webView) {
            return;
        }
        try {
            webView.clearHistory();
        } catch (Throwable unused) {
        }
        webView.loadUrl(str + "?t=" + System.currentTimeMillis());
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$openHtmlViewer$2(Throwable th) {
        toast("读不了这个文件：" + String.valueOf(th));
    }

    private void copyMediaToCache(File file) {
        File file2 = new File(file, "media");
        file2.mkdirs();
        int[] iArr = {0};
        try {
            copyMediaDir(new File(ViewSinkProvider.viewDir(this), "media"), file2, iArr);
        } catch (Throwable th) {
            Log.w("TimChat", "copyMediaToCache ex " + String.valueOf(th));
        }
        Log.i("TimChat", "copyMediaToCache: " + iArr[0]);
    }

    private void copyMediaDir(File fromDir, File toDir, int[] count) {
        File[] fs = fromDir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.getName().startsWith(".")) continue;
            File dst = new File(toDir, f.getName());
            if (f.isDirectory()) {
                dst.mkdirs();
                copyMediaDir(f, dst, count);
            } else {
                try {
                    try (java.io.FileInputStream in = new java.io.FileInputStream(f);
                         java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    count[0]++;
                } catch (Throwable err) {
                    // 单个文件失败跳过
                }
            }
        }
    }

    private static String mimeByName(String str) {
        String lowerCase = str == null ? "" : str.toLowerCase(Locale.ROOT);
        if (lowerCase.endsWith(".jpg") || lowerCase.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lowerCase.endsWith(".png")) {
            return "image/png";
        }
        if (lowerCase.endsWith(".gif")) {
            return "image/gif";
        }
        if (lowerCase.endsWith(".webp")) {
            return "image/webp";
        }
        if (lowerCase.endsWith(".bmp")) {
            return "image/bmp";
        }
        if (lowerCase.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (lowerCase.endsWith(".mkv")) {
            return "video/x-matroska";
        }
        if (lowerCase.endsWith(".webm")) {
            return "video/webm";
        }
        if (lowerCase.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lowerCase.endsWith(".m4a") || lowerCase.endsWith(".aac")) {
            return "audio/mp4";
        }
        if (lowerCase.endsWith(".amr")) {
            return "audio/amr";
        }
        if (lowerCase.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lowerCase.endsWith(".ogg") || lowerCase.endsWith(".opus")) {
            return "audio/ogg";
        }
        return "application/octet-stream";
    }

    /* JADX INFO: Access modifiers changed from: private */
    public WebResourceResponse serveStoredMedia(String str) {
        try {
            String str2 = "Download/TIMChatExport/media/" + Uri.decode(str);
            String name = new File(str2).getName();
            String strSubstring = str2.substring(0, str2.length() - name.length());
            Uri contentUri = MediaStore.Files.getContentUri("external");
            Cursor cursorQuery = getContentResolver().query(contentUri, new String[]{"_id", "mime_type"}, "_display_name=? AND relative_path=?", new String[]{name, strSubstring}, null);
            if (cursorQuery == null) {
                return null;
            }
            try {
                if (cursorQuery.moveToFirst()) {
                    long j = cursorQuery.getLong(0);
                    String string = cursorQuery.getString(1);
                    if (string == null || string.equals("application/octet-stream")) {
                        string = mimeByName(name);
                    }
                    InputStream inputStreamOpenInputStream = getContentResolver().openInputStream(ContentUris.withAppendedId(contentUri, j));
                    if (inputStreamOpenInputStream != null) {
                        return new WebResourceResponse(string, "utf-8", inputStreamOpenInputStream);
                    }
                }
                return null;
            } finally {
                cursorQuery.close();
            }
        } catch (Throwable unused) {
            return null;
        }
    }

    private View buildMediaPage() {
        if (!this.mediaLoaded) {
            loadMedia();
        }
        applyMediaFilter();
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        if (this.mediaAll.isEmpty()) {
            ScrollView scrollView = new ScrollView(this);
            scrollView.setVerticalScrollBarEnabled(false);
            LinearLayout linearLayout2 = new LinearLayout(this);
            linearLayout2.setOrientation(1);
            linearLayout2.setPadding(dp(16.0f), dp(6.0f), dp(16.0f), dp(24.0f));
            LinearLayout linearLayoutCard = card();
            linearLayoutCard.addView(tv("还没有导出媒体", 16.0f, Theme.txt(this), Theme.medium()));
            TextView textViewTv = tv("去「导出」页勾选「同时导出媒体」并导出，这里就能直接看图片 / 视频 / 语音。", 12.5f, Theme.muted(this), null);
            textViewTv.setLineSpacing(dp(3.0f), 1.2f);
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
            layoutParams.topMargin = dp(6.0f);
            linearLayoutCard.addView(textViewTv, layoutParams);
            TextView textViewTv2 = tv("去导出 ›", 12.5f, Theme.accent(this), Theme.medium());
            textViewTv2.setPadding(0, dp(12.0f), 0, dp(2.0f));
            textViewTv2.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda57
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$buildMediaPage$0(view);
                }
            });
            linearLayoutCard.addView(textViewTv2);
            linearLayout2.addView(linearLayoutCard, gap(0, 8, 0, 0));
            scrollView.addView(linearLayout2);
            return scrollView;
        }
        FlowLayout flowLayout = new FlowLayout(this);
        flowLayout.setGaps(dp(8.0f), dp(8.0f));
        flowLayout.setPadding(dp(16.0f), dp(4.0f), dp(16.0f), dp(10.0f));
        String[][] strArr = {new String[]{"all", "全部 " + this.mediaAll.size()}, new String[]{"image", "图片 " + mediaCount("image")}, new String[]{"video", "视频 " + mediaCount("video")}, new String[]{"voice", "语音 " + mediaCount("voice")}, new String[]{"file", "文件 " + mediaCount("file")}, new String[]{"missing", "本地缺失 " + mediaCount("missing")}};
        for (int i = 0; i < 6; i++) {
            final String[] strArr2 = strArr[i];
            flowLayout.addView(chip(strArr2[1], this.mediaFilter.equals(strArr2[0]), new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda58
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$buildMediaPage$1(strArr2);
                }
            }));
        }
        linearLayout.addView(flowLayout);
        ListView listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setVerticalScrollBarEnabled(false);
        listView.setClipToPadding(false);
        listView.setPadding(dp(12.0f), 0, dp(12.0f), dp(20.0f));
        listView.setAdapter((ListAdapter) new MediaAdapter(this.mediaShown));
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda59
            @Override // android.widget.AdapterView.OnItemClickListener
            public final void onItemClick(AdapterView adapterView, View view, int i2, long j) {
                MainActivity.this.lambda$buildMediaPage$2(adapterView, view, i2, j);
            }
        });
        linearLayout.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        return linearLayout;
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildMediaPage$0(View view) {
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildMediaPage$1(String[] strArr) {
        this.mediaFilter = strArr[0];
        showTab(2);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildMediaPage$2(AdapterView adapterView, View view, int i, long j) {
        if (i < 0 || i >= this.mediaShown.size()) {
            return;
        }
        openMedia(this.mediaShown.get(i));
    }

    private Uri mediaStoreUri(MediaRow mediaRow) {
        if (mediaRow == null || mediaRow.rel == null || mediaRow.rel.isEmpty() || Build.VERSION.SDK_INT < 29) {
            return null;
        }
        String str = "Download/TIMChatExport/" + mediaRow.rel;
        String name = new File(str).getName();
        try {
            Uri contentUri = MediaStore.Files.getContentUri("external");
            Cursor cursorQuery = getContentResolver().query(contentUri, new String[]{"_id"}, "_display_name=? AND relative_path=?", new String[]{name, str.substring(0, str.length() - name.length())}, null);
            if (cursorQuery != null) {
                try {
                    if (cursorQuery.moveToFirst()) {
                        return ContentUris.withAppendedId(contentUri, cursorQuery.getLong(0));
                    }
                } finally {
                    cursorQuery.close();
                }
            }
        } catch (Throwable unused) {
        }
        return null;
    }

    private String[] neededMediaPerms() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{"android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO"};
        }
        return new String[]{"android.permission.READ_EXTERNAL_STORAGE"};
    }

    private boolean hasMediaPerms() {
        for (String str : neededMediaPerms()) {
            if (checkSelfPermission(str) != 0) {
                return false;
            }
        }
        return true;
    }

    private void openMedia(MediaRow mediaRow) {
        if (mediaRow.missing) {
            toast("TIM 本地没有这个文件，导出时已标记缺失");
        } else if (!hasMediaPerms()) {
            this.pendingMedia = mediaRow;
            requestPermissions(neededMediaPerms(), REQ_MEDIA_PERM);
        } else {
            openMediaNow(mediaRow);
        }
    }

    @Override // android.app.Activity
    public void onRequestPermissionsResult(int i, String[] strArr, int[] iArr) {
        super.onRequestPermissionsResult(i, strArr, iArr);
        if (i != REQ_MEDIA_PERM) {
            return;
        }
        MediaRow mediaRow = this.pendingMedia;
        this.pendingMedia = null;
        if (mediaRow == null) {
            return;
        }
        if (hasMediaPerms()) {
            openMediaNow(mediaRow);
        } else {
            toast("没给读取媒体的权限，打不开导出目录里的文件");
        }
    }

    private void openMediaNow(MediaRow mediaRow) {
        String str;
        if (mediaRow.missing) {
            toast("TIM 本地没有这个文件，导出时已标记缺失");
            return;
        }
        if ("image".equals(mediaRow.kind)) {
            str = "image/*";
        } else if ("video".equals(mediaRow.kind)) {
            str = "video/*";
        } else {
            str = "voice".equals(mediaRow.kind) ? "audio/*" : "*/*";
        }
        Uri uriMediaStoreUri = mediaStoreUri(mediaRow);
        if (uriMediaStoreUri != null) {
            try {
                Intent intent = new Intent("android.intent.action.VIEW");
                intent.setDataAndType(uriMediaStoreUri, str);
                intent.addFlags(268435457);
                startActivity(intent);
                return;
            } catch (Throwable unused) {
            }
        }
        File fileMediaFile = mediaFile(mediaRow);
        if (fileMediaFile != null && fileMediaFile.exists()) {
            try {
                Intent intent2 = new Intent("android.intent.action.VIEW");
                intent2.setDataAndType(Uri.fromFile(fileMediaFile), str);
                intent2.addFlags(268435457);
                startActivity(intent2);
                return;
            } catch (Throwable unused2) {
            }
        }
        toast("文件不在 Download/TIMChatExport 里：\n" + (mediaRow.rel == null ? "" : mediaRow.rel));
    }

    private final class MediaAdapter extends BaseAdapter {
        final ArrayList<MediaRow> rows;

        @Override // android.widget.Adapter
        public long getItemId(int i) {
            return i;
        }

        MediaAdapter(ArrayList<MediaRow> arrayList) {
            this.rows = arrayList;
        }

        @Override // android.widget.Adapter
        public int getCount() {
            return this.rows.size();
        }

        @Override // android.widget.Adapter
        public Object getItem(int i) {
            return this.rows.get(i);
        }

        @Override // android.widget.Adapter
        public View getView(int i, View view, ViewGroup viewGroup) {
            String str;
            MediaRow mediaRow = this.rows.get(i);
            LinearLayout linearLayout = new LinearLayout(MainActivity.this);
            linearLayout.setOrientation(0);
            linearLayout.setGravity(16);
            linearLayout.setPadding(MainActivity.this.dp(12.0f), MainActivity.this.dp(9.0f), MainActivity.this.dp(12.0f), MainActivity.this.dp(9.0f));
            int iCard = Theme.card(MainActivity.this);
            MainActivity mainActivity = MainActivity.this;
            linearLayout.setBackground(Theme.ripple(iCard, Theme.edgeOn(mainActivity, Theme.card(mainActivity)), MainActivity.this.dp(16.0f), MainActivity.this.dp(1.0f)));
            if ("image".equals(mediaRow.kind)) {
                str = "🖼";
            } else if ("video".equals(mediaRow.kind)) {
                str = "🎬";
            } else {
                str = "voice".equals(mediaRow.kind) ? "🎤" : "📎";
            }
            MainActivity mainActivity2 = MainActivity.this;
            if (mediaRow.missing) {
                str = "⚠";
            }
            TextView textViewTv = mainActivity2.tv(str, 18.0f, mediaRow.missing ? Theme.amber(MainActivity.this) : Theme.accent(MainActivity.this), null);
            textViewTv.setGravity(17);
            textViewTv.setBackground(Theme.round(Theme.inset(MainActivity.this), MainActivity.this.dp(12.0f)));
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(MainActivity.this.dp(44.0f), MainActivity.this.dp(44.0f));
            layoutParams.rightMargin = MainActivity.this.dp(10.0f);
            linearLayout.addView(textViewTv, layoutParams);
            LinearLayout linearLayout2 = new LinearLayout(MainActivity.this);
            linearLayout2.setOrientation(1);
            String str2 = (mediaRow.sender == null || mediaRow.sender.isEmpty()) ? mediaRow.chatName : mediaRow.sender;
            if (mediaRow.mine) {
                str2 = "我";
            }
            MainActivity mainActivity3 = MainActivity.this;
            linearLayout2.addView(mainActivity3.tv(str2, 12.5f, Theme.txt(mainActivity3), Theme.medium()));
            String str3 = mediaRow.chatName + " · " + MainActivity.fmtListTime(mediaRow.ts);
            if (mediaRow.missing) {
                str3 = str3 + " · 未下载";
            } else if (mediaRow.size > 0) {
                str3 = str3 + " · " + MainActivity.fmtSize(mediaRow.size);
            }
            if (mediaRow.dur > 0) {
                str3 = str3 + " · " + (mediaRow.dur / 1000) + "s";
            }
            MainActivity mainActivity4 = MainActivity.this;
            TextView textViewTv2 = mainActivity4.tv(str3, 11.0f, Theme.muted(mainActivity4), null);
            textViewTv2.setMaxLines(1);
            textViewTv2.setEllipsize(TextUtils.TruncateAt.END);
            linearLayout2.addView(textViewTv2);
            linearLayout.addView(linearLayout2, MainActivity.this.lp(0, -2, 1));
            linearLayout.addView(MainActivity.this.tv(mediaRow.missing ? "—" : "›", 12.5f, mediaRow.missing ? Theme.faint(MainActivity.this) : Theme.accent(MainActivity.this), null));
            LinearLayout linearLayout3 = new LinearLayout(MainActivity.this);
            linearLayout3.setPadding(0, MainActivity.this.dp(4.0f), 0, 0);
            linearLayout3.addView(linearLayout, new LinearLayout.LayoutParams(-1, -2));
            return linearLayout3;
        }
    }

    private View buildExportPage() {
        String str;
        ScrollView scrollView = new ScrollView(this);
        int i = 0;
        scrollView.setVerticalScrollBarEnabled(false);
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setPadding(dp(16.0f), dp(4.0f), dp(16.0f), dp(26.0f));
        scrollView.addView(linearLayout);
        LinearLayout linearLayoutCard = card();
        linearLayoutCard.addView(tv("同步 与 导出", 16.0f, Theme.txt(this), Theme.medium()));
        TextView textViewTv = tv("① 同步：把 TIM 里最新的会话列表 / 消息刷到本应用（只更新查看缓存，不生成文件）\n② 导出：按下面的范围 · 格式生成文件到 Download/TIMChatExport/，并在「文件」页可直接打开", 11.0f, Theme.muted(this), null);
        textViewTv.setLineSpacing(dp(3.0f), 1.25f);
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
        layoutParams.topMargin = dp(4.0f);
        linearLayoutCard.addView(textViewTv, layoutParams);
        LinearLayout linearLayout2 = new LinearLayout(this);
        linearLayout2.setOrientation(0);
        TextView textViewTv2 = tv("先同步一下", 12.5f, Theme.accent(this), Theme.medium());
        textViewTv2.setPadding(dp(2.0f), dp(10.0f), dp(12.0f), dp(2.0f));
        textViewTv2.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda5
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$buildExportPage$0(view);
            }
        });
        linearLayout2.addView(textViewTv2);
        LinearLayout.LayoutParams layoutParams2 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams2.topMargin = dp(2.0f);
        linearLayoutCard.addView(linearLayout2, layoutParams2);
        linearLayout.addView(linearLayoutCard, gap(0, 4, 0, 2));
        HashMap<String, String> exportInfo = readExportInfo();
        if (!exportInfo.isEmpty()) {
            LinearLayout linearLayoutCard2 = card();
            LinearLayout linearLayout3 = new LinearLayout(this);
            linearLayout3.setOrientation(0);
            linearLayout3.setGravity(16);
            LinearLayout linearLayout4 = new LinearLayout(this);
            linearLayout4.setOrientation(1);
            linearLayout4.addView(tv("上次导出", 16.0f, Theme.txt(this), Theme.medium()));
            String str2 = exportInfo.get("time");
            if (str2 == null) {
                str2 = "";
            }
            String str3 = str2 + "\n" + exportInfo.getOrDefault("chats", "0") + " 个会话 · " + fmtCount(parseLong(exportInfo.getOrDefault("msgs", "0"))) + " 条消息";
            if (parseLong(exportInfo.getOrDefault("media", "0")) > 0) {
                str3 = str3 + " · 媒体 " + exportInfo.getOrDefault("media", "0");
                long j = parseLong(exportInfo.getOrDefault("mediaMissing", "0"));
                if (j > 0) {
                    str3 = str3 + "（缺失 " + j + "）";
                }
            }
            TextView textViewTv3 = tv(str3, 11.0f, Theme.muted(this), null);
            textViewTv3.setLineSpacing(dp(3.0f), 1.15f);
            LinearLayout.LayoutParams layoutParams3 = new LinearLayout.LayoutParams(-1, -2);
            layoutParams3.topMargin = dp(3.0f);
            linearLayout4.addView(textViewTv3, layoutParams3);
            i = 0;
            linearLayout3.addView(linearLayout4, lp(0, -2, 1));
            TextView textViewTv4 = tv("查看内容 ›", 12.5f, Theme.accent(this), Theme.medium());
            textViewTv4.setPadding(dp(8.0f), dp(8.0f), 0, dp(8.0f));
            textViewTv4.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda8
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$buildExportPage$1(view);
                }
            });
            linearLayout3.addView(textViewTv4);
            linearLayoutCard2.addView(linearLayout3);
            linearLayout.addView(linearLayoutCard2, gap(0, 6, 0, 4));
        }
        linearLayout.addView(section("范围"));
        LinearLayout linearLayoutCard3 = card();
        LinearLayout linearLayout5 = new LinearLayout(this);
        linearLayout5.setOrientation(i);
        linearLayout5.setGravity(16);
        LinearLayout linearLayout6 = new LinearLayout(this);
        linearLayout6.setOrientation(1);
        linearLayout6.addView(tv(this.selected.isEmpty() ? "全部会话" : "已选 " + this.selected.size() + " 个会话", 21.0f, Theme.txt(this), Theme.medium()));
        if (this.selected.isEmpty()) {
            str = "共 " + this.chats.size() + " 个会话、" + fmtCount(totalMsgs()) + " 条消息";
        } else {
            str = "已选 " + fmtCount(selectedMsgs()) + " 条 / 共 " + fmtCount(totalMsgs()) + " 条";
        }
        TextView textViewTv5 = tv(str, 12.5f, Theme.muted(this), null);
        LinearLayout.LayoutParams layoutParams4 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams4.topMargin = dp(3.0f);
        linearLayout6.addView(textViewTv5, layoutParams4);
        linearLayout5.addView(linearLayout6, lp(0, -2, 1));
        TextView textViewTv6 = tv(this.selected.isEmpty() ? "选择会话 ›" : "重选 ›", 12.5f, Theme.accent(this), Theme.medium());
        textViewTv6.setPadding(dp(10.0f), dp(8.0f), dp(4.0f), dp(8.0f));
        textViewTv6.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda9
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$buildExportPage$2(view);
            }
        });
        linearLayout5.addView(textViewTv6);
        linearLayoutCard3.addView(linearLayout5);
        if (!this.selected.isEmpty()) {
            TextView textViewTv7 = tv("清除选择，改为导出全部", 11.0f, Theme.faint(this), null);
            textViewTv7.setPadding(0, dp(10.0f), 0, dp(2.0f));
            textViewTv7.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda10
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$buildExportPage$3(view);
                }
            });
            linearLayoutCard3.addView(textViewTv7);
        }
        linearLayout.addView(linearLayoutCard3);
        linearLayout.addView(section("格式 · 可多选"));
        LinearLayout linearLayoutCard4 = card();
        FlowLayout flowLayout = new FlowLayout(this);
        flowLayout.setGaps(dp(8.0f), dp(8.0f));
        String[][] strArr = {new String[]{"txt", "TXT 文本"}, new String[]{"md", "Markdown"}, new String[]{"html", "HTML 网页"}, new String[]{"json", "JSON"}, new String[]{"jsonl", "JSONL"}, new String[]{"csv", "CSV 表格"}};
        for (int i2 = 0; i2 < 6; i2++) {
            final String[] strArr2 = strArr[i2];
            flowLayout.addView(chip(strArr2[1], this.fmtSel.contains(strArr2[0]), new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda11
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$buildExportPage$4(strArr2);
                }
            }));
        }
        linearLayoutCard4.addView(flowLayout);
        TextView textViewTv8 = tv("HTML 可直接用浏览器打开；TXT 会在 chats/ 里按会话各出一份", 10.0f, Theme.faint(this), null);
        LinearLayout.LayoutParams layoutParams5 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams5.topMargin = dp(10.0f);
        linearLayoutCard4.addView(textViewTv8, layoutParams5);
        linearLayout.addView(linearLayoutCard4);
        linearLayout.addView(section("时间范围"));
        LinearLayout linearLayoutCard5 = card();
        FlowLayout flowLayout2 = new FlowLayout(this);
        flowLayout2.setGaps(dp(8.0f), dp(8.0f));
        String[][] strArr3 = {new String[]{"all", "全部"}, new String[]{"7d", "近 7 天"}, new String[]{"30d", "近 30 天"}, new String[]{"year", "今年"}};
        for (int i3 = 0; i3 < 4; i3++) {
            final String[] strArr4 = strArr3[i3];
            flowLayout2.addView(chip(strArr4[1], this.rangeSel.equals(strArr4[0]), new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda12
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$buildExportPage$5(strArr4);
                }
            }));
        }
        linearLayoutCard5.addView(flowLayout2);
        linearLayout.addView(linearLayoutCard5);
        linearLayout.addView(section("内容"));
        LinearLayout linearLayoutCard6 = card();
        FlowLayout flowLayout3 = new FlowLayout(this);
        flowLayout3.setGaps(dp(8.0f), dp(8.0f));
        String[][] strArr5 = {new String[]{"all", "全部内容"}, new String[]{"text", "仅文字"}, new String[]{"media", "仅图片 / 视频 / 语音"}, new String[]{"file", "仅文件"}};
        for (int i4 = 0; i4 < 4; i4++) {
            final String[] strArr6 = strArr5[i4];
            flowLayout3.addView(chip(strArr6[1], this.typeSel.equals(strArr6[0]), new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda13
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$buildExportPage$6(strArr6);
                }
            }));
        }
        linearLayoutCard6.addView(flowLayout3);
        linearLayout.addView(linearLayoutCard6);
        linearLayout.addView(section("其他"));
        LinearLayout linearLayoutCard7 = card();
        LinearLayout linearLayout7 = new LinearLayout(this);
        linearLayout7.setGravity(16);
        LinearLayout linearLayout8 = new LinearLayout(this);
        linearLayout8.setOrientation(1);
        linearLayout8.addView(tv("打包为 ZIP", 16.0f, Theme.txt(this), Theme.medium()));
        linearLayout8.addView(tv("把生成的文件打进一个压缩包，只留一个文件（导出媒体时 ZIP 可能到 GB 级，会很久）", 11.0f, Theme.faint(this), null));
        linearLayout7.addView(linearLayout8, lp(0, -2, 1));
        Switch r5 = new Switch(this);
        r5.setChecked(this.zipSel);
        r5.setThumbTintList(ColorStateList.valueOf(this.zipSel ? Theme.accent(this) : Theme.faint(this)));
        r5.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda14
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$buildExportPage$7(compoundButton, z);
            }
        });
        linearLayout7.addView(r5);
        linearLayoutCard7.addView(linearLayout7);
        LinearLayout linearLayout9 = new LinearLayout(this);
        linearLayout9.setGravity(16);
        LinearLayout linearLayout10 = new LinearLayout(this);
        linearLayout10.setOrientation(1);
        linearLayout10.addView(tv("增量导出", 16.0f, Theme.txt(this), Theme.medium()));
        linearLayout10.addView(tv("只导出上次之后的新消息，并追加到已有文件，不再清空重来", 11.0f, Theme.faint(this), null));
        linearLayout9.addView(linearLayout10, lp(0, -2, 1));
        Switch r6 = new Switch(this);
        r6.setChecked(this.incrSel);
        r6.setThumbTintList(ColorStateList.valueOf(this.incrSel ? Theme.accent(this) : Theme.faint(this)));
        r6.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda15
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$buildExportPage$8(compoundButton, z);
            }
        });
        linearLayout9.addView(r6);
        LinearLayout.LayoutParams layoutParams6 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams6.topMargin = dp(14.0f);
        linearLayoutCard7.addView(linearLayout9, layoutParams6);
        LinearLayout linearLayout11 = new LinearLayout(this);
        linearLayout11.setGravity(16);
        LinearLayout linearLayout12 = new LinearLayout(this);
        linearLayout12.setOrientation(1);
        linearLayout12.addView(tv("同时导出媒体", 16.0f, Theme.txt(this), Theme.medium()));
        linearLayout12.addView(tv("图片 / 语音 / 视频 / 文件复制到 media/，HTML 里直接显示", 11.0f, Theme.faint(this), null));
        linearLayout11.addView(linearLayout12, lp(0, -2, 1));
        Switch r7 = new Switch(this);
        r7.setChecked(this.mediaSel);
        r7.setThumbTintList(ColorStateList.valueOf(this.mediaSel ? Theme.accent(this) : Theme.faint(this)));
        r7.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda16
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$buildExportPage$9(compoundButton, z);
            }
        });
        linearLayout11.addView(r7);
        LinearLayout.LayoutParams layoutParams7 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams7.topMargin = dp(14.0f);
        linearLayoutCard7.addView(linearLayout11, layoutParams7);
        LinearLayout linearLayout13 = new LinearLayout(this);
        linearLayout13.setGravity(16);
        LinearLayout linearLayout14 = new LinearLayout(this);
        linearLayout14.setOrientation(1);
        linearLayout14.addView(tv("内核补媒体", 16.0f, Theme.txt(this), Theme.medium()));
        linearLayout14.addView(tv("本地缺的图片 / 语音 / 视频，用 TIM 内核自带的下载能力补齐（自动带 rkey），重复的只存一份", 11.0f, Theme.faint(this), null));
        linearLayout13.addView(linearLayout14, lp(0, -2, 1));
        Switch r8 = new Switch(this);
        r8.setChecked(this.onlineSel);
        r8.setThumbTintList(ColorStateList.valueOf(this.onlineSel ? Theme.accent(this) : Theme.faint(this)));
        r8.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda6
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$buildExportPage$10(compoundButton, z);
            }
        });
        linearLayout13.addView(r8);
        LinearLayout.LayoutParams layoutParams8 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams8.topMargin = dp(14.0f);
        linearLayoutCard7.addView(linearLayout13, layoutParams8);
        linearLayout.addView(linearLayoutCard7);
        Button buttonActionButton = actionButton("开始导出" + (this.selected.isEmpty() ? " · 全部会话" : " · " + this.selected.size() + " 个会话"), 0);
        buttonActionButton.setTextSize(2, 15.0f);
        buttonActionButton.setGravity(17);
        buttonActionButton.setSingleLine(false);
        buttonActionButton.setMinimumHeight(dp(54.0f));
        buttonActionButton.setPadding(dp(16.0f), dp(14.0f), dp(16.0f), dp(14.0f));
        buttonActionButton.setBackgroundTintList(null);
        buttonActionButton.setBackground(Theme.ripple(Theme.accent(this), 0, dp(18.0f), 0.0f));
        LinearLayout.LayoutParams layoutParams9 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams9.topMargin = dp(18.0f);
        buttonActionButton.setOnClickListener(new View.OnClickListener() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda7
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$buildExportPage$11(view);
            }
        });
        linearLayout.addView(buttonActionButton, layoutParams9);
        TextView textViewTv9 = tv("", 12.5f, Theme.muted(this), null);
        this.exportStatus = textViewTv9;
        textViewTv9.setLineSpacing(dp(2.0f), 1.15f);
        LinearLayout.LayoutParams layoutParams10 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams10.topMargin = dp(12.0f);
        this.exportStatus.setLayoutParams(layoutParams10);
        if (this.exportStartedAt > 0) {
            this.exportStatus.setText("TIM 正在导出，完成后会回到这里显示结果。");
            this.exportStatus.setTextColor(Theme.muted(this));
        } else {
            String str4 = this.lastResult;
            if (str4 != null && !str4.isEmpty()) {
                TextView textView = this.exportStatus;
                String str5 = this.lastResultOk ? "✓ 上次导出：" : "✕ 上次导出失败：";
                String str6 = this.lastResult;
                long j2 = this.lastResultAt;
                textView.setText(str5 + str6 + (j2 > 0 ? "\n" + fmtFull(j2) : ""));
                this.exportStatus.setTextColor(this.lastResultOk ? Theme.green(this) : Theme.pink(this));
            } else {
                this.exportStatus.setVisibility(8);
            }
        }
        linearLayout.addView(this.exportStatus);
        return scrollView;
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$0(View view) {
        syncFromTim();
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$1(View view) {
        this.mediaLoaded = false;
        showTab(2);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$2(View view) {
        this.selMode = true;
        this.detailChat = null;
        showTab(0);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$3(View view) {
        this.selected.clear();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$4(String[] strArr) {
        if (this.fmtSel.contains(strArr[0])) {
            this.fmtSel.remove(strArr[0]);
        } else {
            this.fmtSel.add(strArr[0]);
        }
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$5(String[] strArr) {
        this.rangeSel = strArr[0];
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$6(String[] strArr) {
        this.typeSel = strArr[0];
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$7(CompoundButton compoundButton, boolean z) {
        this.zipSel = z;
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$8(CompoundButton compoundButton, boolean z) {
        this.incrSel = z;
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$9(CompoundButton compoundButton, boolean z) {
        this.mediaSel = z;
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$10(CompoundButton compoundButton, boolean z) {
        this.onlineSel = z;
        savePrefs();
        showTab(1);
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$buildExportPage$11(View view) {
        doExport();
    }

    private void doExport() {
        if (this.fmtSel.isEmpty()) {
            toast("至少选一种格式");
            return;
        }
        if (this.zipSel && this.fmtSel.size() == 0) {
            toast("至少选一种格式");
            return;
        }
        ExportConfig exportConfig = new ExportConfig();
        if (!this.selected.isEmpty()) {
            exportConfig.chatIds = new HashSet<>(this.selected);
        }
        long jCurrentTimeMillis = System.currentTimeMillis() / 1000;
        if ("7d".equals(this.rangeSel)) {
            exportConfig.from = jCurrentTimeMillis - 604800;
        } else if ("30d".equals(this.rangeSel)) {
            exportConfig.from = jCurrentTimeMillis - 2592000;
        } else if ("year".equals(this.rangeSel)) {
            Calendar calendar = Calendar.getInstance();
            calendar.set(6, 1);
            calendar.set(11, 0);
            calendar.set(12, 0);
            calendar.set(13, 0);
            calendar.set(14, 0);
            exportConfig.from = calendar.getTimeInMillis() / 1000;
        }
        exportConfig.types = this.typeSel;
        exportConfig.formats.clear();
        exportConfig.formats.addAll(this.fmtSel);
        exportConfig.zip = this.zipSel;
        exportConfig.incremental = this.incrSel;
        exportConfig.media = this.mediaSel;
        exportConfig.offlineMedia = !this.onlineSel;
        final Intent intent = new Intent("io.github.wlmosv_png.timchat.action.EXPORT");
        intent.setPackage(TIM_PKG);
        intent.putExtra("cfg", exportConfig.toJson());
        this.exportStartedAt = System.currentTimeMillis();
        TextView textView = this.exportStatus;
        if (textView != null) {
            textView.setVisibility(0);
            this.exportStatus.setTextColor(Theme.muted(this));
            this.exportStatus.setText("TIM 正在导出，完成后会回到这里显示结果。");
        }
        try {
            Intent intent2 = new Intent();
            intent2.setComponent(new ComponentName(TIM_PKG, TIM_ACT));
            intent2.addFlags(809631744);
            startActivity(intent2);
            try {
                toast("正在导出，TIM 里会显示进度");
            } catch (Throwable unused) {
            }
            this.mainH.postDelayed(new Runnable() { // from class: io.github.wlmosv_png.timchat.MainActivity$$ExternalSyntheticLambda67
                @Override // java.lang.Runnable
                public final void run() {
                    MainActivity.this.lambda$doExport$0(intent);
                }
            }, 600L);
        } catch (Throwable unused2) {
            sendBroadcast(intent);
            toast("已通知 TIM 开始导出");
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public /* synthetic */ void lambda$doExport$0(Intent intent) {
        try {
            sendBroadcast(intent);
        } catch (Throwable unused) {
        }
    }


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
