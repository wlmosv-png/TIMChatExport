package io.github.wlmosv_png.timchat;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.View;

/**
 * 外观单一出处：深色（Default）/ 浅色（Day）两套色板 + 字号阶梯 + 圆角与可点背景。
 *
 * 设计取舍沿用 WPAForge「Obsidian」与 TGAutoSign 的做法：
 *   - 近黑底 + 卡片一档一档托起来，卡片靠极低对比描边定界；
 *   - 强调色只做「选中 / 主操作 / 小节标记」，不铺面积；
 *   - 字号收敛成 12 档（见 FS_*），跨页复用同一档；
 *   - 圆角三档：卡片 16 / 胶囊 12 / 按钮 12；可点元素必须有按下反馈。
 * 深浅色默认跟系统 uiMode，用户可在「关于」页手动覆盖（0 自动 / 1 浅 / 2 深）。
 */
final class Theme {
    private Theme() {}

    // ---------------------------------------------------------------- 色板
    // 索引：0 bg 1 card 2 inset 3 txt 4 muted 5 faint 6 accent 7 onAccent
    //       8 green 9 amber 10 pink 11 line 12 accentBg 13 edge
    // M3 分层：bg(surface) → card(surfaceContainer) → inset(surfaceContainerHigh)
    private static final int I_BG = 0, I_CARD = 1, I_INSET = 2, I_TXT = 3, I_MUTED = 4,
            I_FAINT = 5, I_ACCENT = 6, I_ONACC = 7, I_GREEN = 8, I_AMBER = 9,
            I_PINK = 10, I_LINE = 11, I_ACCBG = 12, I_EDGE = 13,
            I_HIGH = 14;

    private static final int[] DAY = {
            0xFFF6F8FC, 0xFFFFFFFF, 0xFFEBEFF6, 0xFF121922, 0xFF5C6879, 0xFF8C97A8,
            0xFF3A66D8, 0xFFFFFFFF, 0xFF1B8A4B, 0xFFB07200, 0xFFC43D4D,
            0x14000000, 0xFFE3ECFF, 0x14000000,
            0xFFE4E9F2
    };
    private static final int[] NIGHT = {
            0xFF0E1116, 0xFF161A21, 0xFF1E232B, 0xFFE8EDF4, 0xFF9AA6B8, 0xFF5E6B80,
            0xFF8FB8FF, 0xFF0B223F, 0xFF4ADE80, 0xFFF5B341, 0xFFFF6B7A,
            0x24FFFFFF, 0xFF1B2A42, 0x26FFFFFF,
            0xFF262C36
    };

    /** 主题模式：0 跟随系统 / 1 浅色 / 2 深色。 */
    static volatile int mode = 0;

    static boolean dark(Context c) {
        if (mode == 1) return false;
        if (mode == 2) return true;
        try {
            return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return true;
        }
    }

    private static int c(Context ctx, int idx) {
        int[] p = dark(ctx) ? NIGHT : DAY;
        return p[idx];
    }

    static int bg(Context c) { return c(c, I_BG); }
    static int card(Context c) { return c(c, I_CARD); }
    static int inset(Context c) { return c(c, I_INSET); }
    static int txt(Context c) { return c(c, I_TXT); }
    static int muted(Context c) { return c(c, I_MUTED); }
    static int faint(Context c) { return c(c, I_FAINT); }
    static int accent(Context c) { return c(c, I_ACCENT); }
    static int onAccent(Context c) { return c(c, I_ONACC); }
    static int green(Context c) { return c(c, I_GREEN); }
    static int amber(Context c) { return c(c, I_AMBER); }
    static int pink(Context c) { return c(c, I_PINK); }
    static int line(Context c) { return c(c, I_LINE); }
    static int accentBg(Context c) { return c(c, I_ACCBG); }
    static int edge(Context c) { return c(c, I_EDGE); }
    static int high(Context c) { return c(c, I_HIGH); }

    /** 把带 alpha 的 fg 合成到不透明 base 上，得到实色（描边 / 半透明底都用它）。 */
    static int over(int base, int fg) {
        int a = (fg >>> 24) & 0xFF;
        if (a == 255) return fg;
        if (a == 0) return base;
        int br = (base >> 16) & 0xFF, bg = (base >> 8) & 0xFF, bb = base & 0xFF;
        int fr = (fg >> 16) & 0xFF, fg2 = (fg >> 8) & 0xFF, fb = fg & 0xFF;
        int r = (fr * a + br * (255 - a)) / 255;
        int g = (fg2 * a + bg * (255 - a)) / 255;
        int b = (fb * a + bb * (255 - a)) / 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    static int lineOn(Context c, int base) { return over(base, line(c)); }
    static int edgeOn(Context c, int base) { return over(base, edge(c)); }

    /** 给强调色加 alpha（选中的胶囊边框 / 底色）。 */
    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    // ---------------------------------------------------------------- 尺寸
    static int dp(Context c, float v) {
        return Math.max(1, (int) (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()) + 0.5f));
    }

    static float fontScale(Context c) {
        try {
            float f = c.getResources().getConfiguration().fontScale;
            if (f >= 0.5f && f <= 3f) return f;
        } catch (Throwable ignored) {}
        return 1f;
    }

    /** 「能装下文字」的容器高度（px）：系统字号调大时跟着长高，不裁字。 */
    static int boxPx(Context c, float baseDp) {
        return (int) (dp(c, baseDp) * Math.max(1f, fontScale(c)) + 0.5f);
    }

    // ---------------------------------------------------------------- 字号阶梯（sp）
    static final float FS_HERO = 26f;     // 页面标题
    static final float FS_DISPLAY = 21f;  // 卡片级大数字 / 大标题
    static final float FS_STAT = 18f;     // 统计数字
    static final float FS_TITLE = 16f;    // 卡片标题 / 会话名
    static final float FS_STATE = 15f;    // 状态行 / 聊天气泡
    static final float FS_ACTION = 14f;   // 按钮
    static final float FS_MONO = 13f;     // 等宽数据
    static final float FS_BODY = 12.5f;   // 正文
    static final float FS_LOG = 12f;      // 次级正文
    static final float FS_SMALL = 11f;    // 辅助
    static final float FS_LABEL = 10.5f;  // 小标签
    static final float FS_MICRO = 10f;    // 脚注

    static final float RADIUS_CARD = 16f;
    static final float RADIUS_CHIP = 12f;
    static final float RADIUS_BTN = 12f;

    static Typeface medium() { return Typeface.create("sans-serif-medium", Typeface.NORMAL); }
    static Typeface bold() { return Typeface.create("sans-serif", Typeface.BOLD); }
    static Typeface mono() { return Typeface.MONOSPACE; }
    static Typeface monoBold() { return Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); }

    // ---------------------------------------------------------------- 背景
    static Drawable round(int fill, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        return g;
    }

    static Drawable roundStroked(int fill, int edgeColor, float radiusPx, float strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        if (strokePx > 0) g.setStroke(Math.max(1, Math.round(strokePx)), edgeColor);
        return g;
    }

    static Drawable circle(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        return g;
    }

    /**
     * 头像：主题色系两段渐变圆 + 一圈极淡描边。
     * 比纯色圆更有层次，描边把它从背景里轻轻托出来。
     */
    static Drawable avatar(Context c, String name, boolean group) {
        int[] pal = dark(c)
                ? new int[]{0xFF2F6FCE, 0xFF2B8A6E, 0xFF7A5BD0, 0xFFB04A86, 0xFF3E7F9A, 0xFF9A6B2F}
                : new int[]{0xFF4C82E0, 0xFF2F9E7E, 0xFF7B63D6, 0xFFB8568F, 0xFF4A8FA8, 0xFFA67A3C};
        int h = Math.abs((name == null ? "" : name).hashCode());
        int base = group ? pal[h % 3] : pal[h % pal.length];
        int deep = over(base, withAlpha(accent(c), 0x3D));
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColors(new int[]{base, deep});
        g.setStroke(dp(c, 1), edgeOn(c, bg(c)));
        return g;
    }

    static int rippleColorOf(int bg) {
        int r = (bg >> 16) & 0xFF, g = (bg >> 8) & 0xFF, b = bg & 0xFF;
        int lum = (r * 299 + g * 587 + b * 114) / 1000;
        return lum > 140 ? 0x33000000 : 0x33FFFFFF;
    }

    static Drawable ripple(int fill, int edgeColor, float radiusPx, float strokePx) {
        Drawable base = edgeColor == 0 ? round(fill, radiusPx) : roundStroked(fill, edgeColor, radiusPx, strokePx);
        RippleDrawable rd = new RippleDrawable(ColorStateList.valueOf(rippleColorOf(fill)), base, null);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{-android.R.attr.state_enabled}, round(fill, radiusPx));
        sld.addState(new int[]{android.R.attr.state_enabled}, rd);
        return sld;
    }

    /** 选中态胶囊的配色：强调色底 + 强调色描边（TGAutoSign chip 同款）。 */
    static Drawable chipBg(Context ctx, boolean on, float radiusPx) {
        if (on) {
            return roundStroked(accentBg(ctx), withAlpha(accent(ctx), 0x66), radiusPx, dp(ctx, 1));
        }
        return round(high(ctx), radiusPx);
    }

    /** 让 View 的按下反馈统一走水波纹。 */
    static void tappable(View v) {
        v.setClickable(true);
        v.setHapticFeedbackEnabled(false);
    }

    // ---------------------------------------------------------------- 质感组件
    /** 竖向渐变胶囊（高级质感：深→浅同色系，比纯色更厚重）。 */
    static Drawable gradientRound(int[] colors, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
        g.setColors(colors);
        g.setCornerRadius(radiusPx);
        return g;
    }

    /** 强调色胶囊渐变：深强调 → 浅强调，再叠一层高光描边。 */
    static Drawable accentGradient(Context c, float radiusPx, float strokePx) {
        int a = accent(c);
        int deep = over(a, withAlpha(a, 0x66));
        return gradientRound(new int[]{deep, a}, radiusPx)
                .mutate();
    }

    /** 图标徽章：圆形，强调色渐变底，放一个符号（⟳/↓/✓ 等）居中。 */
    static Drawable iconBadge(Context c, String glyph, boolean active) {
        GradientDrawable g = new GradientDrawable();
        g.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
        int a = accent(c);
        g.setColors(new int[]{over(a, withAlpha(a, 0x55)), a});
        g.setShape(GradientDrawable.OVAL);
        g.setStroke(dp(c, 1.5f), withAlpha(a, active ? 0x00 : 0x44));
        return g;
    }

    /** 半透明玻璃感浅底 + 细描边（用于次级图标按钮）。 */
    static Drawable glassInset(Context c, float radiusPx, float strokePx) {
        int in = inset(c);
        return roundStroked(in, lineOn(c, in), radiusPx, strokePx);
    }

    /** 强调色渐变两端色值（供需要自行拼渐变的场合）。 */
    static int[] accentGradientColors(Context c) {
        int a = accent(c);
        return new int[]{over(a, withAlpha(a, 0x55)), a};
    }
}
