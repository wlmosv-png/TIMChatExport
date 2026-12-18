package io.github.wlmosv_png.timchat;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

/** 自动换行的标签流式布局（只处理水平排列 + 换行）。 */
public class FlowLayout extends ViewGroup {
    private int hGap = 0, vGap = 0;

    public FlowLayout(Context c) { super(c); }
    public FlowLayout(Context c, AttributeSet a) { super(c, a); }

    public void setGaps(int h, int v) { hGap = h; vGap = v; }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int maxWidth = width - getPaddingLeft() - getPaddingRight();
        int x = 0, y = 0, rowH = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View ch = getChildAt(i);
            if (ch.getVisibility() == GONE) continue;
            int cwSpec = MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST);
            int chSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            ch.measure(cwSpec, chSpec);
            int cw = ch.getMeasuredWidth(), chh = ch.getMeasuredHeight();
            if (x > 0 && x + cw > maxWidth) {
                x = 0;
                y += rowH + vGap;
                rowH = 0;
            }
            x += cw + hGap;
            if (chh > rowH) rowH = chh;
        }
        int height = y + rowH + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(width, height + getMeasuredStateExtra());
    }

    private int getMeasuredStateExtra() { return 0; }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int maxWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        int x = 0, y = getPaddingTop(), rowH = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View ch = getChildAt(i);
            if (ch.getVisibility() == GONE) continue;
            int cw = ch.getMeasuredWidth(), chh = ch.getMeasuredHeight();
            if (x > 0 && x + cw > maxWidth) {
                x = 0;
                y += rowH + vGap;
                rowH = 0;
            }
            ch.layout(getPaddingLeft() + x, y, getPaddingLeft() + x + cw, y + chh);
            x += cw + hGap;
            if (chh > rowH) rowH = chh;
        }
    }
}
